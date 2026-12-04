package com.metricplatform.runtimeimpl.agent;

import java.util.ArrayList;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import com.metricplatform.runtimeimpl.agent.OverAllState.ReplaceAllWith;
import com.metricplatform.runtimeimpl.helper.AgentRunHelper;
import com.metricplatform.runtimeimpl.helper.ConversationTranscript;
import com.metricplatform.runtimeimpl.helper.SummarizationHelper;
import com.metricplatform.runtimeimpl.persistence.RunStartContext;
import com.metricplatform.runtimeimpl.persistence.ConversationRunStatus;
import com.metricplatform.runtimeimpl.persistence.Saver;
import com.metricplatform.runtimeimpl.tool.executor.AgentToolCallingManager;
import lombok.Setter;
import lombok.experimental.Accessors;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.MessagePart;
import org.springframework.ai.chat.messages.part.ReasoningPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.chat.messages.part.StreamingParts;
import org.springframework.ai.chat.metadata.FinishReasonCategory;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.MessageAggregator;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.util.Assert;
import org.springframework.util.StringUtils;

import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * 每个实例受理一次用户提问，在本轮内循环调用模型和工具。
 * 同一会话串行执行；不同会话可并发，因此传入的模型和工具也应支持并发使用。
 */
public final class ReactAgent {

    /** 模型执行或保存本轮结果失败时向客户端返回的说明。 */
    private static final String RUN_FAILED = "本轮未完成，请检查模型或对话存储后重试。";
    /** 客户端取消时写入运行历史的说明。 */
    private static final String RUN_CANCELLED = "本轮已停止，已执行的步骤可在历史中查看。";
    /** 迭代次数耗尽时写入运行历史的说明。 */
    private static final String RUN_LIMIT = "已达到最大执行轮次，未生成最终回答。";

    /** 构建器未指定限制时，单次提问允许的模型调用次数。 */
    private static final int DEFAULT_MAX_ITERATIONS = 10;

    /** 工具上下文使用的默认 Agent 名称。 */
    private static final String DEFAULT_NAME = "react_agent";

    /** 没有显式配置时随每次模型请求发送的系统指令。 */
    private static final String DEFAULT_SYSTEM_PROMPT = "你是一个能够使用工具完成任务的助手。根据工具结果回答，信息不足时说明限制。";

    /** 传给工具上下文的 Agent 名称。 */
    private final String name;

    /** 负责本轮推理和流式输出的模型客户端。 */
    private final ChatModel model;

    /** 每轮调用模型前按列表顺序执行的 Hook。 */
    private final List<AgentHook> agentHooks;

    /** 每次调用模型时放在历史记录之前的系统指令。 */
    private final String systemPrompt;

    /** 声明和执行工具，管理整批工具回执的生命周期。 */
    private final AgentToolCallingManager agentToolCallingManager;

    /** 一次用户提问允许的最大模型调用次数。 */
    private final int maxIterations;

    /** 跨提问复用的会话存储，负责登记运行并提交消息和终态。 */
    private final Saver saver;

    /** 本实例唯一受理的持久化运行 ID，登记前为空。 */
    private String runId;
    /** 当前模型调用轮次，首次发起模型请求时增至 1。 */
    private int modelIteration;
    /** 下一条待写入消息的运行内序号。序号 0 已在登记时分配给用户提问。 */
    private int nextMessageSequence = 1;
    /** 当前模型轮次已接收且尚未写入历史的可见正文，模型回调与取消收尾可能在不同线程访问。 */
    private final StringBuffer pendingAssistantText = new StringBuffer();

    private ReactAgent(Builder builder) {
        Assert.hasText(builder.name, "Agent 名称不能为空");
        Assert.notNull(builder.model, "必须提供 ChatModel");
        Assert.notNull(builder.saver, "必须提供对话存储");
        this.saver = builder.saver;
        this.name = builder.name;
        this.model = builder.model;
        this.agentHooks = List.copyOf(builder.agentHooks);
        this.systemPrompt = builder.systemPrompt;
        this.maxIterations = builder.maxIterations;
        Assert.notNull(builder.agentToolCallingManager, "必须提供工具管理器");
        this.agentToolCallingManager = builder.agentToolCallingManager;
    }

    /**
     * 逐轮消费模型的真实流式输出；完整聚合并校验一轮后才允许执行工具。
     * 取消订阅会中断等待中的模型流，并保留已完成工具的配对消息。
     */
    public Flux<AgentEvent> stream(String input, String sessionId) {
        return stream(input, sessionId, Map.of());
    }

    /** 同一次提问的所有工具调用共享上下文，下一次提问重新传入。 */
    public synchronized Flux<AgentEvent> stream(String input, String sessionId, Map<String, Object> toolContext) {
        Assert.hasText(input, "用户输入不能为空");
        Assert.hasText(sessionId, "会话标识不能为空");
        Assert.state(this.runId == null, "每个 ReactAgent 只能受理一次提问");
        // 入场在 HTTP 返回 SSE 前完成，重复提交同一活动会话立即返回冲突。
        UserMessage question = new UserMessage(input);
        RunStartContext runStart = this.saver.begin(sessionId, question);
        this.runId = runStart.getRunId();
        // 订阅执行和订阅前取消竞争同一运行的收尾权，避免重复启动或重复提交终态。
        AtomicBoolean executionClaimed = new AtomicBoolean();
        return Flux.<AgentEvent>create(sink -> {
            if (!executionClaimed.compareAndSet(false, true)) {
                sink.complete();
                return;
            }
            execute(question, sessionId, runStart, sink, toolContext);
        }).subscribeOn(Schedulers.boundedElastic(), false).doOnCancel(() -> {
            if (executionClaimed.compareAndSet(false, true)) {
                Schedulers.boundedElastic().schedule(this::finishStopped);
            }
        });
    }

    private void execute(UserMessage question, String sessionId, RunStartContext runStart, FluxSink<AgentEvent> sink,
            Map<String, Object> toolContext) {
        try {
            OverAllState state = new OverAllState(runStart.getState());
            if (!runStart.isCheckpointRestored() && StringUtils.hasText(this.systemPrompt)) {
                state.updateState(Map.of(AgentHook.MESSAGES, new SystemMessage(this.systemPrompt)));
            }
            state.updateState(Map.of(AgentHook.MESSAGES, question));
            RunnableConfig config = new RunnableConfig(sessionId,
                    Map.of(ToolCallRequestContext.RUN_ID, runId, RunnableConfig.AGENT_NAME_KEY, name));
            AgentRunHelper.publish(sink, AgentEventTypeEnum.STARTED, sessionId, 0, null, null, null);
            while (modelIteration < this.maxIterations && !AgentRunHelper.isCancelled(sink)) {
                modelIteration++;
                state.updateState(Map.of(ToolCallRequestContext.MODEL_ITERATION, modelIteration));
                ToolCallingChatOptions options = agentToolCallingManager.modelOptions(
                        model.getOptions(), name, sessionId, toolContext);
                config.context().put(AgentHook.MODEL_OPTIONS, options);
                for (AgentHook hook : agentHooks) {
                    if (AgentRunHelper.isCancelled(sink)) break;
                    Map<String, Object> updates = Mono.fromFuture(hook.beforeModel(state, config)).block();
                    state.updateState(updates);
                }
                if (AgentRunHelper.isCancelled(sink)) break;
                Prompt prompt = new Prompt(ConversationTranscript.copyMessages(state.messages()), options);
                AgentRunHelper.publish(sink, AgentEventTypeEnum.MODEL_STARTED, sessionId, modelIteration, null, null, null);
                ChatResponse response = streamModel(prompt, sessionId, sink);
                if (AgentRunHelper.isCancelled(sink)) {
                    break;
                }
                AssistantMessage reply = requireAssistant(response);
                agentToolCallingManager.validateToolCalls(reply);
                if (!reply.hasToolCalls()) {
                    state.updateState(Map.of(AgentHook.MESSAGES, reply));
                    saver.finishCompleted(runId, nextMessageSequence, modelIteration, state.data(), reply);
                    AgentRunHelper.publish(sink, AgentEventTypeEnum.MODEL_COMPLETED, sessionId, modelIteration, reply.getText(), null, null);
                    AgentRunHelper.publish(sink, AgentEventTypeEnum.COMPLETED, sessionId, modelIteration, reply.getText(), null,
                            AgentTerminalStatus.COMPLETED);
                    return;
                }
                int assistantMessageSequence = appendAssistant(reply);
                AgentRunHelper.publish(sink, AgentEventTypeEnum.MODEL_COMPLETED, sessionId, modelIteration, reply.getText(), null, null);
                Prompt execution = agentToolCallingManager.prepareToolExecution(prompt, sessionId, runId, modelIteration,
                        assistantMessageSequence, sink, (receipt, durationMs) -> appendTool(assistantMessageSequence, receipt, durationMs));
                List<Message> toolHistory = agentToolCallingManager.executeToolCalls(execution, response)
                        .conversationHistory();
                state.updateState(Map.of(AgentHook.MESSAGES, new ReplaceAllWith(ConversationTranscript.copyMessages(toolHistory))));
            }
            if (AgentRunHelper.isCancelled(sink)) {
                finishStopped();
            } else {
                finishIncomplete(ConversationRunStatus.ITERATION_LIMIT, RUN_LIMIT);
                AgentRunHelper.publish(sink, AgentEventTypeEnum.COMPLETED, sessionId, modelIteration, null, null,
                        AgentTerminalStatus.ITERATION_LIMIT);
            }
        } catch (RuntimeException failure) {
            if (AgentRunHelper.isCancelled(sink)) {
                finishStopped();
            } else {
                AgentRunHelper.logFailure(failure);
                finishAbnormally(ConversationRunStatus.FAILED, RUN_FAILED);
                AgentRunHelper.publish(sink, AgentEventTypeEnum.ERROR, sessionId, modelIteration, RUN_FAILED, null,
                        AgentTerminalStatus.FAILED);
            }
        } finally {
            sink.complete();
        }
    }

    private void finishStopped() {
        finishAbnormally(ConversationRunStatus.CANCELLED, RUN_CANCELLED);
    }

    private void finishAbnormally(ConversationRunStatus status, String note) {
        try {
            finishIncomplete(status, note);
        } catch (RuntimeException failure) {
            // DB 失联时不能假报成功；未提交的 Run 由后续冷启动标记中断。
            AgentRunHelper.logFailure(failure);
        }
    }

    private ChatResponse streamModel(Prompt prompt, String sessionId, FluxSink<AgentEvent> sink) {
        AtomicReference<ChatResponse> response = new AtomicReference<>();
        Flux<ChatResponse> chunks = this.model.stream(SummarizationHelper.forInference(prompt)).map(this::separateLegacyReasoning).doOnNext(chunk -> {
            if (chunk.getResult() == null) {
                return;
            }
            AssistantMessage output = chunk.getResult().getOutput();
            if (Boolean.TRUE.equals(output.getMetadata().get("isThought"))) {
                return;
            }
            for (MessagePart part : output.getParts()) {
                if (part instanceof TextPart text && !text.text().isEmpty()
                        && (StreamingParts.partIndex(part) == null || StreamingParts.isPartial(part))) {
                    if (!sink.isCancelled()) pendingAssistantText.append(text.text());
                    AgentRunHelper.publish(sink, AgentEventTypeEnum.TEXT_DELTA, sessionId, modelIteration, text.text(), null, null);
                }
            }
        });
        new MessageAggregator().aggregate(chunks, response::set).blockLast(Duration.ofMinutes(2));
        return response.get();
    }

    private ChatResponse separateLegacyReasoning(ChatResponse response) {
        if (response.getResult() == null) {
            return response;
        }
        Generation generation = response.getResult();
        AssistantMessage output = generation.getOutput();
        if (!Boolean.parseBoolean(String.valueOf(output.getMetadata().get("isThought")))) {
            return response;
        }
        // 在聚合前转为独立推理部分，避免隐藏文本在完成事件中重新成为公开正文。
        List<MessagePart> parts = new ArrayList<>(output.getParts().size());
        for (MessagePart part : output.getParts()) {
            parts.add(part instanceof TextPart text
                    ? new ReasoningPart(text.text(), null, text.payload(), text.attributes()) : part);
        }
        Map<String, Object> metadata = new LinkedHashMap<>(output.getMetadata());
        metadata.remove("isThought");
        AssistantMessage assistant = AssistantMessage.builder().parts(parts).properties(metadata).build();
        return new ChatResponse(List.of(new Generation(assistant, generation.getMetadata())), response.getMetadata());
    }

    private AssistantMessage requireAssistant(ChatResponse response) {
        if (response == null || response.getResult() == null || response.getResult().getOutput() == null) {
            throw new IllegalStateException("模型未返回有效消息");
        }
        FinishReasonCategory category = response.getResult().getMetadata().getFinishReasonCategory();
        if (category == FinishReasonCategory.TRUNCATED || category == FinishReasonCategory.FILTERED) {
            throw new IllegalStateException("模型输出被截断或过滤，不能作为完整回答或工具请求：" + category);
        }
        AssistantMessage assistant = response.getResult().getOutput();
        if (!assistant.hasToolCalls() && !StringUtils.hasText(assistant.getText())) {
            throw new IllegalStateException("模型既未返回最终文本，也未请求工具调用");
        }
        return assistant;
    }

    private int appendAssistant(AssistantMessage message) {
        int assistantMessageSequence = nextMessageSequence;
        saver.appendAssistant(runId, nextMessageSequence, modelIteration, message);
        nextMessageSequence++;
        pendingAssistantText.setLength(0);
        return assistantMessageSequence;
    }

    private void appendTool(int assistantMessageSequence, ToolResultPart receipt, long durationMs) {
        // 工具可能已返回但请求线程被取消，先保存真实回执再恢复中断标记。
        boolean interrupted = Thread.interrupted();
        try {
            saver.appendToolResult(runId, nextMessageSequence, modelIteration, assistantMessageSequence, receipt, durationMs);
            nextMessageSequence++;
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    private void finishIncomplete(ConversationRunStatus status, String note) {
        boolean interrupted = Thread.interrupted();
        try {
            AssistantMessage partialMessage = pendingAssistantText.isEmpty()
                    ? null : new AssistantMessage(pendingAssistantText.toString());
            saver.finishIncomplete(runId, status, note, nextMessageSequence, modelIteration, partialMessage);
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    /**
     * 配置单轮 Agent 使用的模型、存储和工具管理器。
     */
    @Setter
    @Accessors(fluent = true)
    public static final class Builder {

        /** 写入此构建器创建的 Agent 的工具上下文名称。 */
        private String name = DEFAULT_NAME;

        /** 供新建 Agent 共用的模型客户端。 */
        private ChatModel model;

        /** 以列表顺序处理模型请求，默认直接使用原始消息。 */
        private List<AgentHook> agentHooks = List.of();

        /** 注入会话与执行状态的 Saver；复用同一实例及 sessionId 可延续对话。 */
        private Saver saver;

        /** 应用于新建 Agent 的系统指令。 */
        private String systemPrompt = DEFAULT_SYSTEM_PROMPT;

        /** 本 Agent 使用的工具管理器。默认没有注册工具。 */
        private AgentToolCallingManager agentToolCallingManager = new AgentToolCallingManager.Builder().build();

        /** 新建 Agent 在单次提问中允许的模型调用次数。 */
        private int maxIterations = DEFAULT_MAX_ITERATIONS;

        public Builder() {}

        public Builder maxIterations(int maxIterations) {
            Assert.isTrue(maxIterations > 0, "最大迭代次数必须大于 0");
            this.maxIterations = maxIterations;
            return this;
        }

        public ReactAgent build() {
            return new ReactAgent(this);
        }
    }
}
