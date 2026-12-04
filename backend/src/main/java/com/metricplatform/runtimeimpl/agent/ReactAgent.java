package com.metricplatform.runtimeimpl.agent;

import java.util.ArrayList;
import java.time.Duration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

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

    private static final int DEFAULT_MAX_ITERATIONS = 10;

    private static final String DEFAULT_NAME = "react_agent";

    private static final String DEFAULT_SYSTEM_PROMPT = "你是一个能够使用工具完成任务的助手。根据工具结果回答，信息不足时说明限制。";

    private final String name;

    private final ChatModel model;

    private final String systemPrompt;

    private final Map<String, ToolCallback> tools;

    private final int maxIterations;

    private final ConcurrentMap<String, Conversation> conversations = new ConcurrentHashMap<>();

    private ReactAgent(Builder builder) {
        Assert.hasText(builder.name, "Agent 名称不能为空");
        Assert.notNull(builder.model, "必须提供 ChatModel");
        Assert.isTrue(builder.maxIterations > 0, "最大迭代次数必须大于 0");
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
     * 执行一次无跨调用记忆的任务。
     *
     * @throws AgentExecutionException 模型失败、响应无效或达到迭代上限时抛出
     */
    public AssistantMessage call(String input) {
        return requireFinalResponse(invoke(input));
    }

    /**
     * 在指定会话中执行任务并返回最终回答。
     *
     * @throws AgentExecutionException 模型失败、响应无效或达到迭代上限时抛出
     */
    public AssistantMessage call(String input, String threadId) {
        return requireFinalResponse(invoke(input, threadId));
    }

    /**
     * 执行无状态任务并返回完整状态；达到迭代上限时正常返回 ITERATION_LIMIT。
     *
     * @throws AgentExecutionException 模型调用失败或响应无效，异常中包含 FAILED 状态
     */
    public AgentExecutionResult invoke(String input) {
        Assert.hasText(input, "用户输入不能为空");
        return execute(input, null, List.of(), null);
    }

    /**
     * 在实例内维护会话历史，同一会话的读取、执行和保存作为一个串行操作。
     * 已执行工具的记录在模型后续失败时也会保存，不自动重放工具。
     *
     * @throws AgentExecutionException 模型调用失败或响应无效，异常中包含 FAILED 状态
     */
    public AgentExecutionResult invoke(String input, String threadId) {
        Assert.hasText(input, "用户输入不能为空");
        Assert.hasText(threadId, "会话标识不能为空");
        return invokeInConversation(input, threadId, null);
    }

    /**
     * 逐轮消费模型的真实流式输出；完整聚合并校验一轮后才允许执行工具。
     * 取消订阅会中断等待中的模型流，并保留已完成工具的配对消息。
     */
    public Flux<AgentEvent> stream(String input, String threadId) {
        Assert.hasText(input, "用户输入不能为空");
        Assert.hasText(threadId, "会话标识不能为空");
        return Flux.<AgentEvent>create(sink -> {
            try {
                publish(sink, AgentEventTypeEnum.STARTED, threadId, 0, null, null, null);
                AgentExecutionResult result = invokeInConversation(input, threadId, sink);
                publish(sink, AgentEventTypeEnum.COMPLETED, threadId, result.iterations(),
                        result.finalResponse().map(AssistantMessage::getText).orElse(null), null, result.status());
                sink.complete();
            } catch (AgentExecutionException exception) {
                publish(sink, AgentEventTypeEnum.ERROR, threadId, exception.getResult().iterations(),
                        "模型请求失败，请检查模型连接配置或稍后重试。", null, AgentStatusEnum.FAILED);
                sink.complete();
            }
        // MVC 从异步写线程逐项 request，不能把需求调度回正在等待上游的执行线程。
        }).subscribeOn(Schedulers.boundedElastic(), false);
    }

    private AgentExecutionResult invokeInConversation(String input, String threadId, FluxSink<AgentEvent> sink) {
        Conversation conversation = this.conversations.computeIfAbsent(threadId, key -> new Conversation());
        synchronized (conversation) {
            AgentExecutionResult result;
            try {
                result = execute(input, threadId, conversation.messages, sink);
            } catch (AgentExecutionException exception) {
                conversation.messages = copyMessages(exception.getResult().messages());
                throw exception;
            }
            conversation.messages = copyMessages(result.messages());
            return result;
        }
    }

    /**
     * 等待当前会话执行结束后清空其消息历史；保留会话锁以免并发调用分裂为两条历史。
     */
    public void clearMemory(String threadId) {
        Assert.hasText(threadId, "会话标识不能为空");
        Conversation conversation = this.conversations.get(threadId);
        if (conversation != null) {
            synchronized (conversation) {
                conversation.messages = List.of();
            }
        }
    }

    private AssistantMessage requireFinalResponse(AgentExecutionResult result) {
        return result.finalResponse().orElseThrow(() ->
                new AgentExecutionException("Agent 已达到最大迭代次数，尚未生成最终回答", result, null));
    }

    private AgentExecutionResult execute(String input, String threadId, List<Message> history,
            FluxSink<AgentEvent> sink) {
        List<Message> messages = new ArrayList<>(copyMessages(history));
        if (messages.isEmpty() && StringUtils.hasText(this.systemPrompt)) {
            messages.add(new SystemMessage(this.systemPrompt));
        }
        messages.add(new UserMessage(input));
        ToolContext context = new ToolContext(threadId == null ? Map.of("agentName", this.name)
                : Map.of("agentName", this.name, "threadId", threadId));
        int iterations = 0;
        try {
            while (iterations < this.maxIterations) {
                if (isCancelled(sink)) {
                    return result(threadId, messages, iterations, AgentStatusEnum.CANCELLED);
                }
                iterations++;
                // 直接调用 ChatModel，避免 ChatClient 自带的工具循环接管轮次。
                ToolCallingChatOptions.Builder<?> optionsBuilder = this.model.getOptions()
                        instanceof ToolCallingChatOptions modelOptions ? modelOptions.mutate()
                        : ToolCallingChatOptions.builder();
                ToolCallingChatOptions options = optionsBuilder.toolCallbacks(List.copyOf(this.tools.values())).build();
                Prompt prompt = new Prompt(copyMessages(messages), options);
                publish(sink, AgentEventTypeEnum.MODEL_STARTED, threadId, iterations, null, null, null);
                ChatResponse response = sink == null ? this.model.call(prompt)
                        : streamModel(prompt, threadId, iterations, sink);
                if (isCancelled(sink)) {
                    return result(threadId, messages, iterations, AgentStatusEnum.CANCELLED);
                }
                AssistantMessage assistant = requireAssistant(response);
                validateToolCalls(assistant.getToolCalls());
                messages.add(assistant);
                publish(sink, AgentEventTypeEnum.MODEL_COMPLETED, threadId, iterations,
                        assistant.getText(), null, null);
                if (!assistant.hasToolCalls()) {
                    return result(threadId, messages, iterations, AgentStatusEnum.COMPLETED);
                }
                messages.add(executeTools(assistant.getToolCalls(), context, threadId, iterations, sink));
            }
            return result(threadId, messages, iterations, AgentStatusEnum.ITERATION_LIMIT);
        } catch (RuntimeException exception) {
            if (isCancelled(sink)) {
                return result(threadId, messages, iterations, AgentStatusEnum.CANCELLED);
            }
            throw new AgentExecutionException("Agent 执行失败：" + this.name,
                    result(threadId, messages, iterations, AgentStatusEnum.FAILED), exception);
        }
    }

    private ChatResponse streamModel(Prompt prompt, String threadId, int iteration, FluxSink<AgentEvent> sink) {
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
        return sink != null && (sink.isCancelled() || Thread.currentThread().isInterrupted());
    }

    private static void publish(FluxSink<AgentEvent> sink, AgentEventTypeEnum type, String threadId, int iteration,
            String text, AgentToolCall tool, AgentStatusEnum status) {
        if (sink != null && !sink.isCancelled()) {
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
            String threadId, int iteration, FluxSink<AgentEvent> sink) {
        List<ToolResultPart> observations = new ArrayList<>(calls.size());
        for (AssistantMessage.ToolCall call : calls) {
            long started = System.nanoTime();
            ToolCallback tool = this.tools.get(call.name());
            String text;
            boolean error;
            if (isCancelled(sink)) {
                text = "调用已取消，该工具未执行";
                error = true;
            } else if (tool == null) {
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
            publish(sink, AgentEventTypeEnum.TOOL_COMPLETED, threadId, iteration, null,
                    new AgentToolCall(call.id(), call.name(), call.arguments(), text, error,
                            TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)), null);
        }
        return ToolResponseMessage.builder().results(observations).build();
    }

    private AgentExecutionResult result(String threadId, List<Message> messages, int iterations,
            AgentStatusEnum status) {
        return new AgentExecutionResult(this.name, threadId, copyMessages(messages), iterations, status);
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

    private static final class Conversation {

        private List<Message> messages = List.of();
    }

    /**
     * Agent 构建器；工具支持 ToolCallback 或包含 @Tool 方法的对象。
     */
    public static final class Builder {

        private String name = DEFAULT_NAME;

        private ChatModel model;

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
