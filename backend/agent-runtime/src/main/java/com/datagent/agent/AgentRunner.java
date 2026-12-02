package com.datagent.agent;

import com.alibaba.cloud.ai.graph.agent.interceptor.ModelCallHandler;
import com.alibaba.cloud.ai.graph.agent.interceptor.ModelRequest;
import com.alibaba.cloud.ai.graph.agent.interceptor.ModelResponse;
import com.alibaba.cloud.ai.graph.utils.ChatResponseStreamAggregator;
import com.datagent.memory.MemoryRequestAssembly;
import com.datagent.persistence.SessionMessage;
import com.datagent.persistence.SessionStore.ContextInput;
import com.datagent.persistence.SessionStore.GraphRun;
import com.datagent.persistence.SessionStore;
import com.datagent.tool.ToolInvocation;
import com.datagent.tool.execution.ToolExecution;
import com.datagent.tool.git.GitRepositoryFiles.BuildVersion;
import com.openai.errors.OpenAIIoException;
import java.io.EOFException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.metadata.EmptyUsage;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.responses.OpenAiResponsesChatModel;
import org.springframework.ai.openai.responses.OpenAiResponsesMetadata;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** 将一个已取得会话执行权的请求交给 ReAct 图，协调模型、工具和对话回放。 */
@Service
@RequiredArgsConstructor
public class AgentRunner {
    private static final Logger LOG = LoggerFactory.getLogger(AgentRunner.class);
    private static final String FAILURE_LOG = "对话执行失败，runId={}";
    private static final String SEPARATOR = "\n\n";
    private static final String RETRY_HINT = "上次响应没有可见回答。请返回正文或调用所需工具。";
    private static final String COMPLETED = "completed", MAX_OUTPUT_TOKENS = "max_output_tokens";
    private static final int MAX_REQUESTS = 30;
    private static final int MAX_ATTEMPTS = 3;

    /** 管理运行租约、消息序号及最终发布。 */
    private final SessionStore sessions;
    /** 在业务事务边界内校验和执行业务工具。 */
    private final ToolExecution execution;
    /** 配置的模型名称及系统指令。 */
    private final AgentDefinition agent;
    /** 业务模型与摘要模型的传输入口。 */
    private final ChatModel model;
    /** 生成符合当前模型预算的输入视图。 */
    private final ConversationContextService contexts;
    /** 读取每次推理所需的最新长期记忆。 */
    private final MemoryRequestAssembly memories;
    /** 从已发布的 PostgreSQL 检查点恢复成功轮次。 */
    private final SessionGraph graph;

    /** 观察当前运行的模型增量、工具调用及最终结果。 */
    public interface Listener {
        void started();
        void textDelta(int position, String text);
        void toolStarted(int position, SessionMessage.ToolCall call);
        void toolFinished(int position, SessionMessage.ToolCall call, SessionMessage result);
        void completed(int position, String text);
        void failed(int position, String reason);
    }

    public void execute(GraphRun run, Listener listener) {
        new Turn(run, listener).execute();
    }

    /** 每次调用独占这一对象；同一图的模型和工具节点按顺序消费其状态。 */
    private final class Turn extends ReactConversation.Turn {
        /** 本轮服务端身份、会话和环境绑定。 */
        private final GraphRun run;
        /** 接收本轮模型增量、工具调用和已提交的业务结果。 */
        private final Listener listener;
        /** 当前轮的完整消息，用于确定显示位置与发布检查点。 */
        private final List<SessionMessage> transcript = new ArrayList<>();
        /** 本轮已经使用的资产部署版本。 */
        private final BuildVersion version = new BuildVersion();
        /** 尚未提交的正文增量，断流时用于保留已展示的内容。 */
        private final StringBuilder partial = new StringBuilder();
        /** 本轮模型输入的压缩视图。 */
        private ConversationContext context;
        /** 发出工具调用时的请求及其记忆快照版本。 */
        private ModelRequest input;
        /** 本次模型决定调用工具时读到的记忆版本，用于并发写入检查。 */
        private long memoryRevision;
        /** 待下一个模型节点接收的助手工具请求及其私有续传信息。 */
        private AssistantMessage toolRequest;
        /** 发起当前一批调用的助手消息位置。 */
        private int toolPosition;
        /** 此次空答可以使用的工具结果说明。 */
        private String fallback = "";
        /** 按实际请求计算的轮内预算。 */
        private int requests;
        /** 当前模型步骤连续收到空答或无正文断流的次数。 */
        private int retries;
        /** 空答后向模型提示应给出正文或工具调用。 */
        private boolean retryEmpty;

        /** 断流后重试同一请求，正常空答则在下一次系统指令中提示模型。 */
        private boolean retryInterrupted;

        Turn(GraphRun run, Listener listener) {
            this.run = run;
            this.listener = listener;
        }

        void execute() {
            try {
                sessions.recordInput(run);
                transcript.add(run.user());
                listener.started();

                // 仅沿会话已发布的版本恢复；过期的资产摘要需要从原始问题重新组装。
                ContextInput base = graph.history(run, () -> sessions.context(run.runId()));
                UUID active = null;
                if (!base.assetBuilds().isEmpty() || base.checkpoint() != null && base.checkpoint().assetBuildId() != null) {
                    active = execution.verifiedAssetBuild(run.environmentId());
                    if (active == null) throw new IllegalStateException("无法核实环境的生效构建");
                    if (base.checkpoint() != null && base.checkpoint().assetBuildId() != null
                            && !active.equals(base.checkpoint().assetBuildId())) {
                        base = fullHistory();
                    }
                }
                context = contexts.open(base, active);
                version.verify(context.assetBuildId());
                boolean modeling = SessionStore.MODELING.equals(run.mode());
                // 图从本轮用户消息开始，每次模型调用的历史视图由请求拦截器准备。
                ReactConversation conversation = agent.conversation(run.mode());
                String text = conversation.run(model, run.sessionId(), agent.instructions(modeling), run.user().content(), this);
                if (text == null || text.isBlank()) text = fallback;
                SessionMessage answer = SessionMessage.assistant(text, List.of());
                List<SessionMessage> completed = new ArrayList<>(transcript);
                completed.add(answer);
                ContextInput origin = run.checkpointId() == null && base.checkpoint() != null ? fullHistory() : base;
                String id = graph.save(run, origin, completed, context.persistedCheckpoint(), version.buildId());
                int position = sessions.commitGraphReply(run.runId(), answer,
                        context.persistedCheckpoint(), version.buildId(), id);
                listener.completed(position, text);
            } catch (RuntimeException failure) {
                // 包装异常不能掩盖业务原因；已提交的助手消息不再作为部分回答重复写入。
                Throwable cause = failure;
                while (cause.getCause() != null && cause.getCause() != cause) cause = cause.getCause();
                String reason = cause.getMessage() == null ? "对话执行失败" : cause.getMessage();
                LOG.warn(FAILURE_LOG, run.runId(), failure);
                String shown = partial.toString();
                sessions.fail(run.runId(), reason, shown.isBlank() ? "" : shown);
                listener.failed(transcript.size(), reason);
            }
        }

        private ContextInput fullHistory() {
            return graph.history(run, () -> sessions.context(run.runId(), false), false);
        }

        @Override
        public ModelResponse interceptModel(ModelRequest request, ModelCallHandler handler) {
            // 投影历史并注入本次读取的记忆；框架处理实际的模型请求与工具选择。
            if (toolRequest != null) {
                context.appendBatch(toolPosition, transcript.subList(toolPosition, transcript.size()), toolRequest);
                toolRequest = null;
            }
            if (++requests > MAX_REQUESTS) throw new IllegalStateException("已达到模型调用轮数上限");
            if (version.buildId() != null) version.verify(execution.verifiedAssetBuild(run.environmentId()));
            MemoryRequestAssembly.Prepared memory = memories.prepare(run.agentKey(), requests == MAX_REQUESTS);
            memoryRevision = memory.revision();
            String system = request.getSystemMessage().getText() + SEPARATOR + memory.instructions()
                    + (retryEmpty ? SEPARATOR + RETRY_HINT : "");
            input = contexts.prepare(context, request, agent.model(), system, this::summarize);
            sessions.countModelCall(run.runId(), false);
            ModelResponse response = handler.call(input);
            if (!(response.getMessage() instanceof Flux<?> stream)) return response;

            // 只有尚未交付正文的传输中断可以重试；每次重试沿用已落库的工具回执。
            AtomicBoolean delivered = new AtomicBoolean();
            Flux<ChatResponse> checked = observe(stream.cast(ChatResponse.class), input.getOptions().getMaxTokens())
                    .doOnNext(chunk -> {
                        if (chunk.getResult() != null && !chunk.getResult().getOutput().getText().isEmpty()) delivered.set(true);
                    })
                    .onErrorResume(failure -> {
                        if (!interrupted(failure) || delivered.get() || ++retries >= MAX_ATTEMPTS || requests == MAX_REQUESTS)
                            return Flux.error(failure);
                        retryInterrupted = true;
                        return Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("")))));
                    });
            return ModelResponse.of(checked);
        }

        private boolean interrupted(Throwable failure) {
            for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
                if (cause instanceof IOException || cause instanceof OpenAIIoException) return true;
            }
            return false;
        }

        private AssistantMessage summarize(Prompt prompt) {
            sessions.countModelCall(run.runId(), true);
            var result = ChatResponseStreamAggregator.aggregate(observe(model.stream(prompt),
                    prompt.getOptions().getMaxTokens()), false).block();
            if (result == null || result.getResult() == null) throw new IllegalStateException("模型未返回摘要");
            return result.getResult().getOutput();
        }

        private Flux<ChatResponse> observe(Flux<ChatResponse> stream, Integer limit) {
            // 流的最后一个 Responses 状态区分正常结束与断流，实际用量按每次模型交换记录一次。
            AtomicBoolean ended = new AtomicBoolean();
            AtomicReference<Usage> usage = new AtomicReference<>();
            AtomicInteger refusalLength = new AtomicInteger();
            return stream.map(chunk -> {
                if (ended.get()) throw new IllegalStateException("模型终止事件后仍返回数据");
                var metadata = chunk.getMetadata();
                var reported = metadata.getUsage();
                if (reported != null && !(reported instanceof EmptyUsage)) usage.set(reported);
                String status = metadata.get(OpenAiResponsesMetadata.STATUS);
                if (status != null) {
                    ended.set(true);
                    if (!COMPLETED.equals(status)) {
                        if (MAX_OUTPUT_TOKENS.equals(metadata.get(OpenAiResponsesMetadata.INCOMPLETE_REASON)))
                            throw new IllegalStateException("模型达到输出上限，回复被截断");
                        throw new IllegalStateException("模型回复未完成，状态：" + status);
                    }
                    if (limit != null && reported != null && reported.getCompletionTokens() != null
                            && reported.getCompletionTokens() >= limit) throw new IllegalStateException("模型达到输出上限，回复可能被截断");
                }
                // Responses 通过生成元数据累计拒答文本，将新增部分作为普通正文交给框架。
                Generation generation = chunk.getResult();
                if (generation != null) {
                    String refusal = generation.getMetadata().get(OpenAiResponsesMetadata.REFUSAL);
                    if (refusal != null && refusal.length() > refusalLength.get()) {
                        String delta = refusal.substring(refusalLength.getAndSet(refusal.length()));
                        var output = generation.getOutput().mutate().part(TextPart.of(delta)).build();
                        return new ChatResponse(List.of(new Generation(output, generation.getMetadata())), metadata);
                    }
                }
                return chunk;
            }).concatWith(Mono.defer(() -> {
                if (model instanceof OpenAiResponsesChatModel && !ended.get())
                    return Mono.error(new EOFException("模型响应流提前结束，缺少 Responses 终止事件"));
                return Mono.empty();
            })).doOnTerminate(() -> {
                var reported = usage.get();
                if (reported != null) {
                    Integer in = reported.getPromptTokens(), out = reported.getCompletionTokens();
                    sessions.addTokens(run.runId(), in == null ? null : in.longValue(), out == null ? null : out.longValue());
                }
            });
        }

        @Override
        public void textDelta(String text) {
            // 图的 MODEL_DELTA 是正文事件入口，快照和工具回执由各自的业务提交发布。
            partial.append(text);
            listener.textDelta(transcript.size(), text);
        }

        @Override
        public boolean afterModel(AssistantMessage reply) {
            if (retryInterrupted) {
                retryInterrupted = false;
                return true;
            }
            if (!reply.hasToolCalls()) {
                if (!reply.getText().isBlank() || !fallback.isBlank()) return false;
                if (++retries >= MAX_ATTEMPTS || requests == MAX_REQUESTS) throw new IllegalStateException("模型未返回回答");
                retryEmpty = true;
                return true;
            }

            // 框架已聚合整批调用，分派前持久化一次助手消息，后续回执关联同一位置。
            if (requests == MAX_REQUESTS) throw new IllegalStateException("已达到模型调用轮数上限");
            toolRequest = reply;
            SessionMessage assistant = SessionMessage.assistant(reply);
            toolPosition = sessions.append(run.runId(), assistant);
            transcript.add(assistant);
            partial.setLength(0);
            retries = 0;
            retryEmpty = false;
            fallback = "";
            return false;
        }

        @Override
        public SessionMessage invokeTool(ToolDefinition definition, SessionMessage.ToolCall call, Function<ToolInvocation, String> nativeCall) {
            // 使用框架已选定的业务工具，在当前会话的事务和授权范围内执行。
            SessionMessage result = execution.invoke(definition, run.runId(), toolPosition, call, input.getMessages(), memoryRevision,
                    () -> listener.toolStarted(toolPosition, call), version,
                    new ToolExecution.Scope(run.sessionId(), run.agentKey(), run.environmentId()), nativeCall);
            fallback = execution.resultSummary(result);
            finishTool(call, result);
            return result;
        }

        @Override
        public void nativeToolStarted(SessionMessage.ToolCall call) {
            listener.toolStarted(toolPosition, call);
        }

        @Override
        public void nativeToolFinished(SessionMessage.ToolCall call, SessionMessage result) {
            // 框架负责技能的执行，应用仅记录原始工具回执用于界面回放。
            sessions.append(run.runId(), result);
            fallback = "";
            finishTool(call, result);
        }

        private void finishTool(SessionMessage.ToolCall call, SessionMessage result) {
            transcript.add(result);
            listener.toolFinished(toolPosition, call, result);
        }
    }
}
