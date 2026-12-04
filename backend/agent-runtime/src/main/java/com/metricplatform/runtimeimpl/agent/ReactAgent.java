package com.metricplatform.runtimeimpl.agent;

import java.util.ArrayList;
import java.time.Duration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import com.metricplatform.runtimeimpl.persistence.ConversationStore;
import com.metricplatform.runtimeimpl.persistence.ConversationStore.Start;
import com.metricplatform.runtimeimpl.persistence.ConversationStore.Status;
import com.metricplatform.runtimeimpl.persistence.Saver;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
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
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.util.Assert;
import org.springframework.util.StringUtils;

import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;
import reactor.core.scheduler.Schedulers;

/**
 * 本地 ReAct 运行时，显式执行模型、工具、观察结果的循环。
 * 同一会话串行执行；不同会话可并发，因此传入的模型和工具也应支持并发使用。
 */
public final class ReactAgent {

    private static final Logger LOG = LoggerFactory.getLogger(ReactAgent.class);
    private static final String RUN_FAILED = "本轮未完成，请检查模型或对话存储后重试。";
    private static final String RUN_CANCELLED = "已停止，已保存可恢复的内容。";
    private static final String RUN_LIMIT = "已达到最大执行轮次，未生成最终回答。";

    private static final int DEFAULT_MAX_ITERATIONS = 10;

    private static final String DEFAULT_NAME = "react_agent";

    private static final String DEFAULT_SYSTEM_PROMPT = "你是一个能够使用工具完成任务的助手。根据工具结果回答，信息不足时说明限制。";

    private final String name;

    private final ChatModel model;

    private final String systemPrompt;

    private final Map<String, ToolCallback> tools;

    private final int maxIterations;

    private final Saver saver;

    private ReactAgent(Builder builder) {
        Assert.hasText(builder.name, "Agent 名称不能为空");
        Assert.notNull(builder.model, "必须提供 ChatModel");
        Assert.isTrue(builder.maxIterations > 0, "最大迭代次数必须大于 0");
        Assert.notNull(builder.saver, "必须提供对话存储");
        this.saver = builder.saver;
        this.name = builder.name;
        this.model = builder.model;
        this.systemPrompt = builder.systemPrompt;
        this.maxIterations = builder.maxIterations;
        this.tools = new LinkedHashMap<>();
        for (ToolCallback tool : builder.tools) {
            String toolName = tool.getToolDefinition().name();
            Assert.hasText(toolName, "工具名称不能为空");
            Assert.isTrue(!tool.getToolMetadata().returnDirect(), "当前版本不支持 returnDirect 工具：" + toolName);
            Assert.isTrue(!tool.getToolMetadata().requiresConfirmation(),
                    "当前版本不支持需要确认的工具：" + toolName);
            Assert.isTrue(this.tools.putIfAbsent(toolName, tool) == null, "工具名称重复：" + toolName);
        }
    }

    public static Builder builder() {
        return new Builder();
    }

    /**
     * 逐轮消费模型的真实流式输出；完整聚合并校验一轮后才允许执行工具。
     * 取消订阅会中断等待中的模型流，并保留已完成工具的配对消息。
     */
    public Flux<AgentEvent> stream(String input, String threadId) {
        Assert.hasText(input, "用户输入不能为空");
        Assert.hasText(threadId, "会话标识不能为空");
        // 入场在 HTTP 返回 SSE 前完成，重复提交同一活动会话立即返回冲突。
        Start run = this.saver.begin(threadId, input);
        RunJournal journal = new RunJournal(this.saver, run.id());
        AtomicBoolean owned = new AtomicBoolean();
        return Flux.<AgentEvent>create(sink -> {
            if (!owned.compareAndSet(false, true)) {
                sink.complete();
                return;
            }
            execute(input, threadId, run, journal, sink);
        }).subscribeOn(Schedulers.boundedElastic(), false).doOnCancel(() -> {
            if (owned.compareAndSet(false, true)) {
                Schedulers.boundedElastic().schedule(() -> finishStopped(journal));
            }
        });
    }

    public void clearMemory(String threadId) {
        Assert.hasText(threadId, "会话标识不能为空");
        this.saver.clear(threadId);
    }

    private void execute(String input, String threadId, Start run, RunJournal journal, FluxSink<AgentEvent> sink) {
        try {
            List<Message> messages = new ArrayList<>();
            if (StringUtils.hasText(this.systemPrompt)) messages.add(new SystemMessage(this.systemPrompt));
            messages.addAll(ConversationTranscript.replay(run.history()));
            messages.add(new UserMessage(input));
            ToolContext context = new ToolContext(Map.of("agentName", this.name, "threadId", threadId));
            publish(sink, AgentEventTypeEnum.STARTED, threadId, 0, null, null, null);
            while (journal.iteration() < this.maxIterations && !isCancelled(sink)) {
                int iteration = journal.nextIteration();
                ToolCallingChatOptions.Builder<?> optionsBuilder = this.model.getOptions()
                        instanceof ToolCallingChatOptions modelOptions ? modelOptions.mutate()
                        : ToolCallingChatOptions.builder();
                ToolCallingChatOptions options = optionsBuilder.toolCallbacks(List.copyOf(this.tools.values())).build();
                Prompt prompt = new Prompt(copyMessages(messages), options);
                publish(sink, AgentEventTypeEnum.MODEL_STARTED, threadId, iteration, null, null, null);
                ChatResponse response = streamModel(prompt, threadId, iteration, journal, sink);
                if (isCancelled(sink)) break;
                AssistantMessage reply = requireAssistant(response);
                validateToolCalls(reply.getToolCalls());
                if (!reply.hasToolCalls()) {
                    journal.finish(Status.COMPLETED, null, reply);
                    publish(sink, AgentEventTypeEnum.MODEL_COMPLETED, threadId, iteration, reply.getText(), null, null);
                    publish(sink, AgentEventTypeEnum.COMPLETED, threadId, iteration, reply.getText(), null,
                            AgentStatusEnum.COMPLETED);
                    return;
                }
                int assistantSeq = journal.assistant(reply);
                messages.add(reply);
                publish(sink, AgentEventTypeEnum.MODEL_COMPLETED, threadId, iteration, reply.getText(), null, null);
                messages.add(executeTools(reply.getToolCalls(), context, threadId, iteration, journal, assistantSeq, sink));
            }
            if (isCancelled(sink)) {
                finishStopped(journal);
            } else {
                journal.finish(Status.ITERATION_LIMIT, RUN_LIMIT, null);
                publish(sink, AgentEventTypeEnum.COMPLETED, threadId, journal.iteration(), null, null,
                        AgentStatusEnum.ITERATION_LIMIT);
            }
        } catch (RuntimeException failure) {
            if (isCancelled(sink)) {
                finishStopped(journal);
            } else {
                logFailure(failure);
                finishAbnormally(journal, Status.FAILED, RUN_FAILED);
                publish(sink, AgentEventTypeEnum.ERROR, threadId, journal.iteration(), RUN_FAILED, null,
                        AgentStatusEnum.FAILED);
            }
        } finally {
            sink.complete();
        }
    }

    private static void finishStopped(RunJournal journal) {
        finishAbnormally(journal, Status.CANCELLED, RUN_CANCELLED);
    }

    private static void finishAbnormally(RunJournal journal, Status status, String note) {
        try {
            journal.finish(status, note, null);
        } catch (RuntimeException failure) {
            // DB 失联时不能假报成功；未提交的 Run 由后续冷启动标记中断。
            logFailure(failure);
        }
    }

    private static void logFailure(RuntimeException failure) {
        LOG.warn("对话运行异常：{}", failure.getClass().getSimpleName());
    }

    private ChatResponse streamModel(Prompt prompt, String threadId, int iteration,
            RunJournal journal, FluxSink<AgentEvent> sink) {
        AtomicReference<ChatResponse> response = new AtomicReference<>();
        Flux<ChatResponse> chunks = this.model.stream(prompt).map(this::separateLegacyReasoning).doOnNext(chunk -> {
            if (chunk.getResult() == null) {
                return;
            }
            AssistantMessage output = chunk.getResult().getOutput();
            if (Boolean.TRUE.equals(output.getMetadata().get("isThought"))) {
                return;
            }
            for (var part : output.getParts()) {
                if (part instanceof TextPart text && !text.text().isEmpty()
                        && (StreamingParts.partIndex(part) == null || StreamingParts.isPartial(part))) {
                    if (!sink.isCancelled()) journal.delta(text.text());
                    publish(sink, AgentEventTypeEnum.TEXT_DELTA, threadId, iteration, text.text(), null, null);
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

    private static boolean isCancelled(FluxSink<AgentEvent> sink) {
        return sink.isCancelled() || Thread.currentThread().isInterrupted();
    }

    private static void publish(FluxSink<AgentEvent> sink, AgentEventTypeEnum type, String threadId, int iteration,
            String text, AgentToolCall tool, AgentStatusEnum status) {
        if (!sink.isCancelled()) {
            sink.next(new AgentEvent(type, threadId, iteration, text, tool, status));
        }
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

    private void validateToolCalls(List<AssistantMessage.ToolCall> calls) {
        Set<String> ids = new HashSet<>();
        for (AssistantMessage.ToolCall call : calls) {
            Assert.hasText(call.id(), "工具调用 ID 不能为空");
            Assert.hasText(call.name(), "工具调用名称不能为空");
            Assert.isTrue("function".equals(call.type()), "仅支持 function 类型的工具调用");
            Assert.isTrue(ids.add(call.id()), "同一批工具调用的 ID 不能重复");
        }
    }

    private ToolResponseMessage executeTools(List<AssistantMessage.ToolCall> calls, ToolContext context,
            String threadId, int iteration, RunJournal journal, int assistantSeq, FluxSink<AgentEvent> sink) {
        List<ToolResultPart> observations = new ArrayList<>(calls.size());
        for (AssistantMessage.ToolCall call : calls) {
            long started = System.nanoTime();
            ToolCallback tool = this.tools.get(call.name());
            String text;
            boolean error;
            if (isCancelled(sink)) break;
            if (tool == null) {
                publish(sink, AgentEventTypeEnum.TOOL_STARTED, threadId, iteration, null,
                        new AgentToolCall(call.id(), call.name(), call.arguments(), null, false, null), null);
                text = "工具未注册：" + call.name();
                error = true;
            } else {
                publish(sink, AgentEventTypeEnum.TOOL_STARTED, threadId, iteration, null,
                        new AgentToolCall(call.id(), call.name(), call.arguments(), null, false, null), null);
                try {
                    text = Objects.toString(tool.call(call.arguments(), context), "");
                    error = false;
                } catch (RuntimeException exception) {
                    text = "工具执行失败：" + exception.getMessage();
                    error = true;
                }
            }
            observations.add(new ToolResultPart(call.id(), call.name(), List.of(TextPart.of(text)),
                    error, null, Map.of()));
            AgentToolCall result = new AgentToolCall(call.id(), call.name(), call.arguments(), text, error,
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
            journal.tool(assistantSeq, result);
            publish(sink, AgentEventTypeEnum.TOOL_COMPLETED, threadId, iteration, null, result, null);
        }
        return ToolResponseMessage.builder().results(observations).build();
    }

    private static List<Message> copyMessages(List<Message> messages) {
        List<Message> copies = new ArrayList<>(messages.size());
        for (Message message : messages) {
            // Prompt.copy() 在 2.1.0 中会把工具结果降为纯文本，丢失 isError 等字段。
            copies.add(switch (message.getMessageType()) {
                case USER -> ((UserMessage) message).copy();
                case SYSTEM -> ((SystemMessage) message).copy();
                case ASSISTANT -> ((AssistantMessage) message).copy();
                case TOOL -> ((ToolResponseMessage) message).mutate()
                        .metadata(new LinkedHashMap<>(message.getMetadata())).build();
            });
        }
        return copies;
    }

    /**
     * Agent 构建器；工具支持 ToolCallback 或包含 @Tool 方法的对象。
     */
    public static final class Builder {

        private String name = DEFAULT_NAME;

        private ChatModel model;

        private Saver saver;

        private String systemPrompt = DEFAULT_SYSTEM_PROMPT;

        private final List<ToolCallback> tools = new ArrayList<>();

        private int maxIterations = DEFAULT_MAX_ITERATIONS;

        private Builder() {
        }

        public Builder name(String name) {
            this.name = name;
            return this;
        }

        public Builder model(ChatModel model) {
            this.model = model;
            return this;
        }

        /** 注入会话与执行状态的 Saver；复用同一实例及 threadId 可延续对话。 */
        public Builder saver(Saver saver) {
            this.saver = saver;
            return this;
        }

        /** @deprecated 请使用 {@link #saver(Saver)}。 */
        @Deprecated
        public Builder store(ConversationStore store) {
            return saver(store);
        }

        public Builder systemPrompt(String systemPrompt) {
            this.systemPrompt = systemPrompt;
            return this;
        }

        public Builder tools(Object... tools) {
            Assert.notNull(tools, "工具集合不能为空");
            for (Object tool : tools) {
                Assert.notNull(tool, "工具不能为空");
                if (tool instanceof ToolCallback callback) {
                    this.tools.add(callback);
                } else {
                    this.tools.addAll(List.of(ToolCallbacks.from(tool)));
                }
            }
            return this;
        }

        public Builder maxIterations(int maxIterations) {
            this.maxIterations = maxIterations;
            return this;
        }

        public ReactAgent build() {
            return new ReactAgent(this);
        }
    }
}
