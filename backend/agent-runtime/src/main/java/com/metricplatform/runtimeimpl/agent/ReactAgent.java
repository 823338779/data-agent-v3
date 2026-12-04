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

import com.metricplatform.runtimeimpl.persistence.RunStartContext;
import com.metricplatform.runtimeimpl.persistence.ConversationRunStatus;
import com.metricplatform.runtimeimpl.persistence.Saver;
import lombok.AccessLevel;
import lombok.Setter;
import lombok.experimental.Accessors;
import lombok.extern.slf4j.Slf4j;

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
import org.springframework.ai.tool.resolution.StaticToolCallbackResolver;
import org.springframework.ai.tool.support.ToolUtils;
import org.springframework.util.Assert;
import org.springframework.util.StringUtils;

import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;
import reactor.core.scheduler.Schedulers;

/**
 * 每个实例受理一次用户提问，在本轮内循环调用模型和工具。
 * 同一会话串行执行；不同会话可并发，因此传入的模型和工具也应支持并发使用。
 */
@Slf4j
public final class ReactAgent {

    /** 模型执行或保存本轮结果失败时向客户端返回的说明。 */
    private static final String RUN_FAILED = "本轮未完成，请检查模型或对话存储后重试。";
    /** 客户端取消时写入运行历史的说明。 */
    private static final String RUN_CANCELLED = "已停止，已保存可恢复的内容。";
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

    /** 每次调用模型时放在历史记录之前的系统指令。 */
    private final String systemPrompt;

    /** 按注册顺序向模型声明的工具回调。 */
    private final List<ToolCallback> toolCallbacks;

    /** 按模型返回的工具名称查找同一清单中的回调。 */
    private final StaticToolCallbackResolver toolResolver;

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
        this.systemPrompt = builder.systemPrompt;
        this.maxIterations = builder.maxIterations;
        this.toolCallbacks = builder.toolCallbacks;
        this.toolResolver = builder.toolResolver;
    }

    public static Builder builder() {
        return new Builder();
    }

    /**
     * 逐轮消费模型的真实流式输出；完整聚合并校验一轮后才允许执行工具。
     * 取消订阅会中断等待中的模型流，并保留已完成工具的配对消息。
     */
    public synchronized Flux<AgentEvent> stream(String input, String sessionId) {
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
            execute(question, sessionId, runStart, sink);
        }).subscribeOn(Schedulers.boundedElastic(), false).doOnCancel(() -> {
            if (executionClaimed.compareAndSet(false, true)) {
                Schedulers.boundedElastic().schedule(this::finishStopped);
            }
        });
    }

    public void clearMemory(String sessionId) {
        Assert.hasText(sessionId, "会话标识不能为空");
        this.saver.clear(sessionId);
    }

    private void execute(UserMessage question, String sessionId, RunStartContext runStart, FluxSink<AgentEvent> sink) {
        try {
            List<Message> messages = new ArrayList<>();
            if (StringUtils.hasText(this.systemPrompt)) messages.add(new SystemMessage(this.systemPrompt));
            messages.addAll(ConversationTranscript.replay(runStart.getPreviousRuns()));
            messages.add(question);
            ToolContext context = new ToolContext(Map.of("agentName", this.name, "sessionId", sessionId));
            publish(sink, AgentEventTypeEnum.STARTED, sessionId, 0, null, null, null);
            while (modelIteration < this.maxIterations && !isCancelled(sink)) {
                modelIteration++;
                ToolCallingChatOptions.Builder<?> optionsBuilder = this.model.getOptions()
                        instanceof ToolCallingChatOptions modelOptions ? modelOptions.mutate()
                        : ToolCallingChatOptions.builder();
                ToolCallingChatOptions options = optionsBuilder.toolCallbacks(this.toolCallbacks).build();
                Prompt prompt = new Prompt(copyMessages(messages), options);
                publish(sink, AgentEventTypeEnum.MODEL_STARTED, sessionId, modelIteration, null, null, null);
                ChatResponse response = streamModel(prompt, sessionId, sink);
                if (isCancelled(sink)) {
                    break;
                }
                AssistantMessage reply = requireAssistant(response);
                validateToolCalls(reply.getToolCalls());
                if (!reply.hasToolCalls()) {
                    finish(ConversationRunStatus.COMPLETED, null, reply);
                    publish(sink, AgentEventTypeEnum.MODEL_COMPLETED, sessionId, modelIteration, reply.getText(), null, null);
                    publish(sink, AgentEventTypeEnum.COMPLETED, sessionId, modelIteration, reply.getText(), null,
                            AgentTerminalStatus.COMPLETED);
                    return;
                }
                int assistantMessageSequence = appendAssistant(reply);
                messages.add(reply);
                publish(sink, AgentEventTypeEnum.MODEL_COMPLETED, sessionId, modelIteration, reply.getText(), null, null);
                messages.add(executeTools(reply.getToolCalls(), context, sessionId, assistantMessageSequence, sink));
            }
            if (isCancelled(sink)) {
                finishStopped();
            } else {
                finish(ConversationRunStatus.ITERATION_LIMIT, RUN_LIMIT, null);
                publish(sink, AgentEventTypeEnum.COMPLETED, sessionId, modelIteration, null, null,
                        AgentTerminalStatus.ITERATION_LIMIT);
            }
        } catch (RuntimeException failure) {
            if (isCancelled(sink)) {
                finishStopped();
            } else {
                logFailure(failure);
                finishAbnormally(ConversationRunStatus.FAILED, RUN_FAILED);
                publish(sink, AgentEventTypeEnum.ERROR, sessionId, modelIteration, RUN_FAILED, null,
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
            finish(status, note, null);
        } catch (RuntimeException failure) {
            // DB 失联时不能假报成功；未提交的 Run 由后续冷启动标记中断。
            logFailure(failure);
        }
    }

    private static void logFailure(RuntimeException failure) {
        log.warn("对话运行异常：{}", failure.getClass().getSimpleName());
    }

    private ChatResponse streamModel(Prompt prompt, String sessionId, FluxSink<AgentEvent> sink) {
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
                    if (!sink.isCancelled()) pendingAssistantText.append(text.text());
                    publish(sink, AgentEventTypeEnum.TEXT_DELTA, sessionId, modelIteration, text.text(), null, null);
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

    private static void publish(FluxSink<AgentEvent> sink, AgentEventTypeEnum type, String sessionId, int modelIteration,
            String text, AgentToolCall tool, AgentTerminalStatus status) {
        if (!sink.isCancelled()) {
            sink.next(new AgentEvent(type, sessionId, modelIteration, text, tool, status));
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
            String sessionId, int assistantMessageSequence, FluxSink<AgentEvent> sink) {
        List<ToolResultPart> observations = new ArrayList<>(calls.size());
        for (AssistantMessage.ToolCall call : calls) {
            long started = System.nanoTime();
            ToolCallback tool = this.toolResolver.resolve(call.name());
            String text;
            boolean error;
            if (isCancelled(sink)) break;
            if (tool == null) {
                publish(sink, AgentEventTypeEnum.TOOL_STARTED, sessionId, modelIteration, null,
                        new AgentToolCall(call.id(), call.name(), call.arguments(), null, false, null), null);
                text = "工具未注册：" + call.name();
                error = true;
            } else {
                publish(sink, AgentEventTypeEnum.TOOL_STARTED, sessionId, modelIteration, null,
                        new AgentToolCall(call.id(), call.name(), call.arguments(), null, false, null), null);
                try {
                    text = Objects.toString(tool.call(call.arguments(), context), "");
                    error = false;
                } catch (RuntimeException exception) {
                    text = "工具执行失败：" + exception.getMessage();
                    error = true;
                }
            }
            ToolResultPart receipt = new ToolResultPart(call.id(), call.name(), List.of(TextPart.of(text)),
                    error, null, Map.of());
            observations.add(receipt);
            AgentToolCall result = new AgentToolCall(call.id(), call.name(), call.arguments(), text, error,
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
            appendTool(assistantMessageSequence, receipt, result.getDurationMs());
            publish(sink, AgentEventTypeEnum.TOOL_COMPLETED, sessionId, modelIteration, null, result, null);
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

    private void finish(ConversationRunStatus status, String note, AssistantMessage answer) {
        // 完整回答或最后一段可见正文与终态一起提交，历史读取方才能一次看到两者。
        boolean interrupted = Thread.interrupted();
        try {
            AssistantMessage finalMessage = answer;
            if (finalMessage == null && !pendingAssistantText.isEmpty()) {
                finalMessage = new AssistantMessage(pendingAssistantText.toString());
            }
            saver.finish(runId, status, note, nextMessageSequence, modelIteration, finalMessage);
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    /**
     * Agent 构建器；工具支持 ToolCallback 或包含 @Tool 方法的对象。
     */
    @Setter
    @Accessors(fluent = true)
    public static final class Builder {

        /** 写入此构建器创建的 Agent 的工具上下文名称。 */
        private String name = DEFAULT_NAME;

        /** 供新建 Agent 共用的模型客户端。 */
        private ChatModel model;

        /** 注入会话与执行状态的 Saver；复用同一实例及 sessionId 可延续对话。 */
        private Saver saver;

        /** 应用于新建 Agent 的系统指令。 */
        private String systemPrompt = DEFAULT_SYSTEM_PROMPT;

        /** 新建 Agent 共用的有序回调快照。更改工具清单后，已有 Agent 继续使用原快照。 */
        private List<ToolCallback> toolCallbacks = List.of();

        /** 同一份工具清单只在首次构建时校验并创建解析器。 */
        @Setter(AccessLevel.NONE)
        private StaticToolCallbackResolver toolResolver;

        /** 新建 Agent 在单次提问中允许的模型调用次数。 */
        private int maxIterations = DEFAULT_MAX_ITERATIONS;

        private Builder() {
        }

        public Builder maxIterations(int maxIterations) {
            Assert.isTrue(maxIterations > 0, "最大迭代次数必须大于 0");
            this.maxIterations = maxIterations;
            return this;
        }

        public synchronized Builder tools(Object... tools) {
            Assert.notNull(tools, "工具集合不能为空");
            List<ToolCallback> callbacks = new ArrayList<>(this.toolCallbacks);
            for (Object tool : tools) {
                Assert.notNull(tool, "工具不能为空");
                if (tool instanceof ToolCallback callback) {
                    callbacks.add(callback);
                } else {
                    callbacks.addAll(List.of(ToolCallbacks.from(tool)));
                }
            }
            return toolCallbacks(callbacks);
        }

        /** 设置完整的工具清单，保留调用方的声明顺序。 */
        public synchronized Builder toolCallbacks(List<ToolCallback> callbacks) {
            this.toolCallbacks = List.copyOf(callbacks);
            this.toolResolver = null;
            return this;
        }

        public synchronized ReactAgent build() {
            if (this.toolResolver == null) {
                for (ToolCallback tool : this.toolCallbacks) {
                    String name = tool.getToolDefinition().name();
                    Assert.hasText(name, "工具名称不能为空");
                    Assert.isTrue(!tool.getToolMetadata().returnDirect(), "当前版本不支持 returnDirect 工具：" + name);
                    Assert.isTrue(!tool.getToolMetadata().requiresConfirmation(), "当前版本不支持需要确认的工具：" + name);
                }
                List<String> duplicates = ToolUtils.getDuplicateToolNames(this.toolCallbacks);
                Assert.isTrue(duplicates.isEmpty(), () -> "工具名称重复：" + String.join(", ", duplicates));
                this.toolResolver = new StaticToolCallbackResolver(this.toolCallbacks);
            }
            return new ReactAgent(this);
        }
    }
}
