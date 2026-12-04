package com.metricplatform.runtimeimpl.agent;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.ObjLongConsumer;

import com.metricplatform.runtimeimpl.agent.ToolCallOutcome.Status;
import io.micrometer.observation.ObservationRegistry;
import lombok.Setter;
import lombok.experimental.Accessors;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.observation.DefaultToolCallingObservationConvention;
import org.springframework.ai.tool.observation.ToolCallingObservationContext;
import org.springframework.ai.tool.observation.ToolCallingObservationDocumentation;
import org.springframework.ai.tool.resolution.StaticToolCallbackResolver;
import org.springframework.ai.tool.support.ToolUtils;
import org.springframework.util.Assert;
import org.springframework.util.StringUtils;
import reactor.core.publisher.FluxSink;

/** 持有不可变的工具注册表和外部监听器，可供多个单轮 Agent 共用。 */
@Slf4j
public final class AgentToolCallingManager implements ToolCallingManager {
    /** 已注册工具执行时使用 Spring AI 的标准观测名称和标签。 */
    private static final DefaultToolCallingObservationConvention TOOL_OBSERVATION = new DefaultToolCallingObservationConvention();

    /** 本地工具执行提示中的保留键，用于定位回执写入位置及 SSE 订阅。 */
    private static final String EXECUTION_CONTEXT_KEY = AgentToolCallingManager.class.getName() + ".execution";

    /** 唯一的回调清单，按注册顺序向模型声明工具，也用于创建名称解析器。 */
    private final List<ToolCallback> toolCallbacks;
    /** 按注册名定位实际执行的回调。 */
    private final StaticToolCallbackResolver tools;
    /** 向现有监控系统报告实际进入回调的工具。 */
    private final ObservationRegistry observationRegistry;
    /** 在每个调用前后按顺序同步通知。 */
    private final List<ToolCallLifecycleListener> lifecycleListeners;

    private AgentToolCallingManager(Builder builder) {
        toolCallbacks = List.copyOf(builder.toolCallbacks);
        for (ToolCallback tool : toolCallbacks) {
            String name = tool.getToolDefinition().name();
            Assert.hasText(name, "工具名称不能为空");
            Assert.isTrue(!tool.getToolMetadata().returnDirect(), "当前版本不支持 returnDirect 工具：" + name);
            Assert.isTrue(!tool.getToolMetadata().requiresConfirmation(), "当前版本不支持需要确认的工具：" + name);
        }
        List<String> duplicates = ToolUtils.getDuplicateToolNames(toolCallbacks);
        Assert.isTrue(duplicates.isEmpty(), () -> "工具名称重复：" + String.join(", ", duplicates));
        tools = new StaticToolCallbackResolver(toolCallbacks);
        observationRegistry = builder.observationRegistry;
        lifecycleListeners = List.copyOf(builder.toolCallListeners);
    }

    /** 配置端点和模型使用同一份注册清单。 */
    public List<ToolDefinition> toolDefinitions() {
        return toolCallbacks.stream().map(ToolCallback::getToolDefinition).toList();
    }

    @Override
    public List<ToolDefinition> resolveToolDefinitions(ToolCallingChatOptions options) {
        return toolDefinitions();
    }

    /** 将注册的工具和本次提问的身份写入模型请求选项。 */
    ToolCallingChatOptions modelOptions(ChatOptions defaults, String agentName, String sessionId) {
        var builder = defaults instanceof ToolCallingChatOptions options ? options.mutate() : ToolCallingChatOptions.builder();
        return builder.toolCallbacks(toolCallbacks).toolContext(Map.of("agentName", agentName, "sessionId", sessionId)).build();
    }

    /** 整批校验先于助手消息落库和任何工具副作用。 */
    void validateToolCalls(AssistantMessage assistant) {
        var ids = new HashSet<String>();
        for (var call : assistant.getToolCalls()) {
            Assert.hasText(call.id(), "工具调用 ID 不能为空");
            Assert.hasText(call.name(), "工具调用名称不能为空");
            Assert.isTrue("function".equals(call.type()), "仅支持 function 类型的工具调用");
            Assert.isTrue(ids.add(call.id()), "同一批工具调用的 ID 不能重复");
        }
    }

    /** 为 Spring AI 执行入口绑定当前批次。模型请求和工具回调均只收到公开的上下文。 */
    public Prompt prepareToolExecution(Prompt prompt, String sessionId, String runId, int iteration,
            int assistantSequence, FluxSink<AgentEvent> sink, ObjLongConsumer<ToolResultPart> saveReceipt) {
        var options = (ToolCallingChatOptions) prompt.getOptions();
        var context = new HashMap<>(options.getToolContext());
        context.put(EXECUTION_CONTEXT_KEY, new ToolExecutionBatch(sessionId, runId, iteration, assistantSequence, sink, saveReceipt));
        return new Prompt(prompt.getInstructions(), options.mutate().toolContext(context).build());
    }

    /** 按模型顺序执行已绑定回执写入位置的批次。 */
    @Override
    public ToolExecutionResult executeToolCalls(Prompt prompt, ChatResponse response) {
        var options = (ToolCallingChatOptions) prompt.getOptions();
        var publicContext = new HashMap<>(options.getToolContext());
        Object execution = publicContext.remove(EXECUTION_CONTEXT_KEY);
        Assert.isInstanceOf(ToolExecutionBatch.class, execution, "请先使用 prepareToolExecution 绑定本批的回执写入位置");
        var batch = (ToolExecutionBatch) execution;
        var context = new ToolContext(publicContext);
        var assistant = response.getResult().getOutput();
        var requests = assistant.getToolCalls().stream()
                .map(call -> new ToolCallRequestContext(batch.sessionId, batch.runId, batch.iteration, batch.assistantSequence, call))
                .toList();
        List<ToolResultPart> receipts = new ArrayList<>(requests.size());
        for (int index = 0; index < requests.size(); index++) {
            var request = requests.get(index);
            long started = System.nanoTime();
            if (!batch.cancelled()) {
                notifyListeners(batch, request, listener -> listener.beforeToolCall(request, context));
            }
            // 开始事件本身也可能触发断流。尚未进入回调的调用不能产生副作用。
            if (batch.cancelled()) {
                var cancellation = new CancellationException("工具批次已取消");
                skipRemaining(batch, context, requests, index, cancellation);
                throw cancellation;
            }
            try {
                receipts.add(executeAndCommit(batch, request, context, started));
            } catch (RuntimeException failure) {
                skipRemaining(batch, context, requests, index + 1, failure);
                throw failure;
            }
        }
        List<Message> history = new ArrayList<>(prompt.getInstructions());
        history.add(assistant);
        history.add(ToolResponseMessage.builder().results(receipts).build());
        return ToolExecutionResult.builder().conversationHistory(history).build();
    }

    private void skipRemaining(ToolExecutionBatch batch, ToolContext context, List<ToolCallRequestContext> requests, int first, RuntimeException reason) {
        for (var skipped : requests.subList(first, requests.size())) {
            afterToolCall(batch, context, new ToolCallOutcome(skipped, Status.SKIPPED_BEFORE_EXECUTION, null, null, reason));
        }
    }

    private ToolResultPart executeAndCommit(ToolExecutionBatch batch, ToolCallRequestContext request, ToolContext context,
            long started) {
        var call = request.getToolCall();
        ToolCallback tool = tools.resolve(call.name());
        String text;
        RuntimeException toolFailure = null;
        if (tool == null) {
            text = "工具未注册：" + call.name();
            toolFailure = new IllegalArgumentException(text);
        } else {
            try {
                text = invoke(tool, call, context);
            } catch (RuntimeException failure) {
                toolFailure = failure;
                text = "工具执行失败：" + failure.getMessage();
            }
        }
        var receipt = new ToolResultPart(call.id(), call.name(), List.of(TextPart.of(text)), toolFailure != null, null, Map.of());
        long durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        try {
            batch.saveReceipt.accept(receipt, durationMs);
        } catch (RuntimeException storageFailure) {
            afterToolCall(batch, context, new ToolCallOutcome(request, Status.RECEIPT_WRITE_FAILED, receipt, durationMs, storageFailure));
            throw storageFailure;
        }
        afterToolCall(batch, context, new ToolCallOutcome(request, Status.RECEIPT_COMMITTED, receipt, durationMs, toolFailure));
        return receipt;
    }

    private String invoke(ToolCallback tool, AssistantMessage.ToolCall call, ToolContext context) {
        String arguments = StringUtils.hasText(call.arguments()) ? call.arguments() : "{}";
        var observationContext = ToolCallingObservationContext.builder().toolDefinition(tool.getToolDefinition())
                .toolMetadata(tool.getToolMetadata()).toolCallId(call.id()).toolType(call.type())
                .toolCallArguments(arguments).build();
        return ToolCallingObservationDocumentation.TOOL_CALL
                .observation(null, TOOL_OBSERVATION, () -> observationContext, observationRegistry)
                .observe(() -> {
                    String result = Objects.toString(tool.call(arguments, context), "");
                    observationContext.setToolCallResult(result);
                    return result;
                });
    }

    private void afterToolCall(ToolExecutionBatch batch, ToolContext context, ToolCallOutcome outcome) {
        notifyListeners(batch, outcome.getRequest(), listener -> listener.afterToolCall(outcome.getRequest(), context, outcome));
    }

    private void notifyListeners(ToolExecutionBatch batch, ToolCallRequestContext request,
            Consumer<ToolCallLifecycleListener> callback) {
        for (ToolCallLifecycleListener listener : batch.listeners) {
            try {
                callback.accept(listener);
            } catch (RuntimeException listenerFailure) {
                log.warn("工具生命周期监听器 {} 处理调用 {} 时失败", listener.getClass().getName(),
                        request.getToolCall().id(), listenerFailure);
            }
        }
    }

    /** 仅用于服务端执行。每批固定自己的回执写入位置及事件订阅，供并发会话复用同一管理器。 */
    private final class ToolExecutionBatch {
        /** 同一批工具共享发起请求的会话、运行、模型轮次和助手消息序号。 */
        private final String sessionId;
        private final String runId;
        private final int iteration;
        private final int assistantSequence;
        /** 该批工具向当前提问的订阅发布事件并检测取消。 */
        private final FluxSink<AgentEvent> sink;
        /** 在通知工具结束前按调用顺序提交回执及其耗时。 */
        private final ObjLongConsumer<ToolResultPart> saveReceipt;
        /** 外部监听器优先，最后通过 SSE 发送事件。 */
        private final List<ToolCallLifecycleListener> listeners;

        ToolExecutionBatch(String sessionId, String runId, int iteration, int assistantSequence,
                FluxSink<AgentEvent> sink, ObjLongConsumer<ToolResultPart> saveReceipt) {
            this.sessionId = sessionId;
            this.runId = runId;
            this.iteration = iteration;
            this.assistantSequence = assistantSequence;
            this.sink = sink;
            this.saveReceipt = saveReceipt;
            this.listeners = new ArrayList<>(lifecycleListeners);
            this.listeners.add(sseToolListener(sink));
        }

        boolean cancelled() {
            return sink.isCancelled() || Thread.currentThread().isInterrupted();
        }
    }

    private static ToolCallLifecycleListener sseToolListener(FluxSink<AgentEvent> sink) {
        return new ToolCallLifecycleListener() {
            @Override
            public void beforeToolCall(ToolCallRequestContext request, ToolContext context) {
                var call = request.getToolCall();
                ReactAgent.publish(sink, AgentEventTypeEnum.TOOL_STARTED, request.getSessionId(), request.getModelIteration(), null,
                        new AgentToolCall(call.id(), call.name(), call.arguments(), null, false, null), null);
            }

            @Override
            public void afterToolCall(ToolCallRequestContext request, ToolContext context, ToolCallOutcome outcome) {
                if (outcome.getStatus() != ToolCallOutcome.Status.RECEIPT_COMMITTED) return;
                var call = request.getToolCall();
                var receipt = outcome.getReceipt();
                ReactAgent.publish(sink, AgentEventTypeEnum.TOOL_COMPLETED, request.getSessionId(), request.getModelIteration(), null,
                        new AgentToolCall(call.id(), call.name(), call.arguments(), receipt.toToolResponse().responseData(),
                                receipt.isError(), outcome.getDurationMs()), null);
            }
        };
    }

    public static Builder builder() {
        return new Builder();
    }

    /** 汇集工具与监听器，build 后的配置快照可跨运行安全复用。 */
    @Setter
    @Accessors(fluent = true)
    public static final class Builder {
        /** 按声明顺序注册的可执行工具。 */
        private List<ToolCallback> toolCallbacks = List.of();
        /** 顺序接收每个工具请求前后通知的监听器。 */
        private List<ToolCallLifecycleListener> toolCallListeners = List.of();
        /** 实际工具回调使用的 Micrometer 观测注册表。 */
        private ObservationRegistry observationRegistry = ObservationRegistry.NOOP;

        private Builder() {}

        /** 同一个运行使用固定的监听器清单。 */
        public synchronized Builder toolCallListeners(List<ToolCallLifecycleListener> listeners) {
            this.toolCallListeners = List.copyOf(listeners);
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
            return this;
        }

        public synchronized AgentToolCallingManager build() {
            return new AgentToolCallingManager(this);
        }
    }
}
