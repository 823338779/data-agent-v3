package com.dataagent.runtime.toolexecutor;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;
import com.dataagent.runtime.workflow.HumanInTheLoopHook;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.ObjLongConsumer;

import com.dataagent.model.agent.AgentEvent;
import com.dataagent.model.agent.ToolCallOutcome;
import com.dataagent.model.agent.ToolCallRequestContext;
import com.dataagent.runtime.interceptor.ToolInterceptor;
import com.dataagent.runtime.interceptor.InterceptorChain;
import com.dataagent.runtime.interceptor.ToolCallHandler;
import com.dataagent.tool.workflow.AskUserTool;
import com.dataagent.tool.workflow.UserInputRequired;
import com.dataagent.runtime.helper.AgentRunHelper;
import com.dataagent.model.agent.ToolCallOutcome.Status;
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
import org.springframework.ai.tool.execution.ToolExecutionException;
import org.springframework.ai.tool.execution.ToolExecutionExceptionProcessor;
import org.springframework.ai.tool.execution.DefaultToolExecutionExceptionProcessor;
import org.springframework.ai.tool.support.ToolUtils;
import org.springframework.util.Assert;
import org.springframework.util.StringUtils;

/** 持有不可变的工具注册表和外部监听器，可供多个单轮 Agent 共用。 */
@Slf4j
public final class AgentToolCallingManager implements ToolCallingManager {
    /** 绑定本次执行的 SSE 订阅和回执写入函数，创建工具可见的上下文前取出。 */
    private static final String EVENT_SINK = AgentToolCallingManager.class.getName() + ".eventSink";
    private static final String RECEIPT_WRITER = AgentToolCallingManager.class.getName() + ".receiptWriter";

    /** 按注册顺序声明工具，执行时通过工具名查找回调。 */
    private final Map<String, ToolCallback> toolCallbacksByName;
    /** 在每个调用前后按顺序同步通知。 */
    private final List<ToolCallLifecycleListener> lifecycleListeners;
    private final ToolExecutionExceptionProcessor toolExecutionExceptionProcessor;

    private AgentToolCallingManager(Builder builder) {
        Map<String, ToolCallback> callbacksByName = new LinkedHashMap<>();
        for (ToolCallback tool : builder.toolCallbacks) {
            String name = tool.getToolDefinition().name();
            Assert.hasText(name, "工具名称不能为空");
            Assert.isTrue(!tool.getToolMetadata().returnDirect(), "当前版本不支持 returnDirect 工具：" + name);
            callbacksByName.put(name, tool);
        }
        List<String> duplicates = ToolUtils.getDuplicateToolNames(builder.toolCallbacks);
        Assert.isTrue(duplicates.isEmpty(), () -> "工具名称重复：" + String.join(", ", duplicates));
        toolCallbacksByName = Collections.unmodifiableMap(callbacksByName);
        lifecycleListeners = List.copyOf(builder.toolCallListeners);
        toolExecutionExceptionProcessor = builder.toolExecutionExceptionProcessor;
    }

    /** 配置端点和模型使用同一份注册清单。 */
    public List<ToolDefinition> toolDefinitions() {
        return toolCallbacksByName.values().stream().map(ToolCallback::getToolDefinition).toList();
    }

    @Override
    public List<ToolDefinition> resolveToolDefinitions(ToolCallingChatOptions options) {
        return options.getToolCallbacks().stream().map(ToolCallback::getToolDefinition).toList();
    }

    /** 将注册的工具和本次提问的身份写入模型请求选项。 */
    public ToolCallingChatOptions modelOptions(ChatOptions defaults, String agentName, String sessionId) {
        return modelOptions(defaults, agentName, sessionId, Map.of());
    }

    public ToolCallingChatOptions modelOptions(ChatOptions defaults, String agentName, String sessionId,
            Map<String, Object> toolContext) {
        ToolCallingChatOptions.Builder<? extends ToolCallingChatOptions.Builder<?>> builder =
                defaults instanceof ToolCallingChatOptions options
                        ? options.mutate() : ToolCallingChatOptions.builder();
        return builder.toolCallbacks(List.copyOf(toolCallbacksByName.values()))
                .toolContext(toolContext).toolContext("agentName", agentName)
                .toolContext(ToolCallRequestContext.SESSION_ID, sessionId).build();
    }

    /** 整批校验先于助手消息落库和任何工具副作用。 */
    public void validateToolCalls(AssistantMessage assistant) {
        HashSet<String> ids = new HashSet<>();
        for (AssistantMessage.ToolCall call : assistant.getToolCalls()) {
            Assert.hasText(call.id(), "工具调用 ID 不能为空");
            Assert.hasText(call.name(), "工具调用名称不能为空");
            Assert.isTrue("function".equals(call.type()), "仅支持 function 类型的工具调用");
            Assert.isTrue(ids.add(call.id()), "同一批工具调用的 ID 不能重复");
        }
    }

    /** 为 Spring AI 执行入口绑定当前批次。模型请求和工具回调均只收到公开的上下文。 */
    public Prompt prepareToolExecution(Prompt prompt, String sessionId, String runId, int iteration,
                                       int assistantSequence, Consumer<AgentEvent> events, ObjLongConsumer<ToolResultPart> saveReceipt) {
        ToolCallingChatOptions.Builder<?> options = ((ToolCallingChatOptions) prompt.getOptions()).mutate()
                .toolContext(ToolCallRequestContext.SESSION_ID, sessionId)
                .toolContext(ToolCallRequestContext.RUN_ID, runId)
                .toolContext(ToolCallRequestContext.MODEL_ITERATION, iteration)
                .toolContext(ToolCallRequestContext.ASSISTANT_MESSAGE_SEQUENCE, assistantSequence)
                .toolContext(EVENT_SINK, events)
                .toolContext(RECEIPT_WRITER, saveReceipt);
        return new Prompt(prompt.getInstructions(), options.build());
    }

    /** 按模型顺序执行已绑定回执写入位置的批次。 */
    @Override
    public ToolExecutionResult executeToolCalls(Prompt prompt, ChatResponse response) {
        return executeToolCalls(prompt, response, List.of());
    }

    public ToolExecutionResult executeToolCalls(Prompt prompt, ChatResponse response, List<ToolInterceptor> interceptors) {
        return executeToolCalls(prompt, response, interceptors, null);
    }

    public ToolExecutionResult executeToolCalls(Prompt prompt, ChatResponse response, List<ToolInterceptor> interceptors,
            ToolCallExecutionContext executionContext) {
        return executeReviewedTools(prompt, response, interceptors, executionContext, new HumanInTheLoopHook(), Set.of());
    }

    public ToolExecutionResult executeReviewedTools(Prompt prompt, ChatResponse response, List<ToolInterceptor> interceptors,
            ToolCallExecutionContext executionContext, HumanInTheLoopHook review, Set<AssistantMessage.ToolCall> approved) {
        ToolCallingChatOptions options = (ToolCallingChatOptions) prompt.getOptions();
        Map<String, ToolCallback> availableTools = new LinkedHashMap<>();
        for (ToolCallback tool : options.getToolCallbacks()) {
            availableTools.put(tool.getToolDefinition().name(), tool);
        }
        HashMap<String, Object> publicContext = new HashMap<>(options.getToolContext());
        @SuppressWarnings("unchecked")
        Consumer<AgentEvent> events = (Consumer<AgentEvent>) publicContext.remove(EVENT_SINK);
        @SuppressWarnings("unchecked")
        ObjLongConsumer<ToolResultPart> saveReceipt =
                (ObjLongConsumer<ToolResultPart>) publicContext.remove(RECEIPT_WRITER);
        Assert.isTrue(events != null && saveReceipt != null, "请先使用 prepareToolExecution 绑定本批的事件输出和回执写入位置");
        ToolContext context = new ToolContext(publicContext);
        ArrayList<ToolCallLifecycleListener> listeners = new ArrayList<>(lifecycleListeners);
        listeners.add(AgentRunHelper.sseToolListener(events));
        AssistantMessage assistant = response.getResult().getOutput();
        for (AssistantMessage.ToolCall call : assistant.getToolCalls()) {
            ToolCallback tool = availableTools.get(call.name());
            if (tool != null && !review.allowedDecisions(tool).isEmpty() && !approved.contains(call)) {
                throw new IllegalStateException("工具调用尚未获批：" + call.name());
            }
        }
        List<ToolCallRequestContext> requests = assistant.getToolCalls().stream()
                .map(call -> ToolCallRequestContext.from(context, call))
                .toList();
        List<ToolResultPart> receipts = new ArrayList<>(requests.size());
        for (int index = 0; index < requests.size(); index++) {
            ToolCallRequestContext request = requests.get(index);
            long started = System.nanoTime();
            notifyListeners(listeners, request, listener -> listener.beforeToolCall(request, context));
            try {
                receipts.add(executeAndCommit(request, context, started, saveReceipt, listeners, interceptors,
                        availableTools, executionContext, review, approved));
            } catch (RuntimeException failure) {
                skipRemaining(listeners, context, requests, index + 1, failure);
                throw failure;
            }
        }
        List<Message> history = new ArrayList<>(prompt.getInstructions());
        history.add(assistant);
        history.add(ToolResponseMessage.builder().results(receipts).build());
        return ToolExecutionResult.builder().conversationHistory(history).build();
    }

    public UserInputRequired invokeAskUser(Prompt prompt, AssistantMessage.ToolCall call,
            List<ToolInterceptor> interceptors, ToolCallExecutionContext executionContext) {
        ToolCallingChatOptions options = (ToolCallingChatOptions) prompt.getOptions();
        Assert.state(AskUserTool.NAME.equals(call.name()), "待答调用必须是 ask_user");
        ToolCallback tool = options.getToolCallbacks().stream().filter(t -> call.name().equals(t.getToolDefinition().name()))
                .findFirst().orElseThrow(() -> new IllegalStateException("未提供提问工具"));
        class AskInvocation implements ToolCallHandler {
            private RuntimeException outcome;
            @Override
            public synchronized ToolCallResponse call(ToolCallRequest next) {
                Assert.state(call.id().equals(next.getToolCallId()) && call.name().equals(next.getToolName()),
                        "提问调用身份已变化");
                if (outcome != null) throw outcome;
                Map<String, Object> context = new HashMap<>(options.getToolContext());
                context.putAll(next.getContext());
                context.remove(EVENT_SINK);
                context.remove(RECEIPT_WRITER);
                try {
                    tool.call(next.getArguments(), new ToolContext(context));
                    throw new IllegalStateException("提问工具未请求用户回答");
                } catch (RuntimeException result) {
                    outcome = result;
                    throw result;
                }
            }
        }
        AskInvocation invocation = new AskInvocation();
        try {
            InterceptorChain.chainToolInterceptors(interceptors, invocation).call(toolRequest(call, executionContext));
        } catch (UserInputRequired signal) {
            Assert.state(invocation.outcome == signal, "提问信号与实际工具调用不匹配");
            return signal;
        }
        throw new IllegalStateException("提问调用未发出暂停信号");
    }

    private static ToolCallRequest toolRequest(AssistantMessage.ToolCall call, ToolCallExecutionContext executionContext) {
        return ToolCallRequest.builder().toolCall(call)
                .context(executionContext == null ? Map.of() : executionContext.config().metadata().orElse(Map.of()))
                .executionContext(executionContext).build();
    }

    private void skipRemaining(List<ToolCallLifecycleListener> listeners, ToolContext context,
            List<ToolCallRequestContext> requests, int first, RuntimeException reason) {
        for (ToolCallRequestContext skipped : requests.subList(first, requests.size())) {
            afterToolCall(listeners, context, new ToolCallOutcome(skipped, Status.SKIPPED_BEFORE_EXECUTION, null, null, reason));
        }
    }

    private ToolResultPart executeAndCommit(ToolCallRequestContext request, ToolContext context, long started,
            ObjLongConsumer<ToolResultPart> saveReceipt, List<ToolCallLifecycleListener> listeners,
            List<ToolInterceptor> interceptors, Map<String, ToolCallback> availableTools,
            ToolCallExecutionContext executionContext, HumanInTheLoopHook review, Set<AssistantMessage.ToolCall> approved) {
        AssistantMessage.ToolCall call = request.getToolCall();
        ToolCallResponse result;
        AtomicReference<Throwable> toolFailure = new AtomicReference<>();
        try {
            ToolCallRequest invocation = toolRequest(call, executionContext);
            result = InterceptorChain.chainToolInterceptors(interceptors, next -> {
                ToolCallback tool = availableTools.get(next.getToolName());
                if (approved.contains(call) || (tool != null && !review.allowedDecisions(tool).isEmpty())) {
                    boolean unchanged = call.id().equals(next.getToolCallId()) && call.name().equals(next.getToolName())
                            && Objects.equals(call.arguments(), next.getArguments());
                    if (!approved.contains(call) || !unchanged) throw new IllegalStateException("调用与已批准的工具或参数不匹配");
                }
                if (tool == null) {
                    IllegalArgumentException failure = new IllegalArgumentException("工具未注册：" + next.getToolName());
                    toolFailure.set(failure);
                    return ToolCallResponse.error(next.getToolCallId(), next.getToolName(), failure);
                }
                String arguments = StringUtils.hasText(next.getArguments()) ? next.getArguments() : "{}";
                Map<String, Object> callbackContext = new HashMap<>(context.getContext());
                callbackContext.putAll(next.getContext());
                toolFailure.set(null);
                try {
                    String text = Objects.toString(tool.call(arguments, new ToolContext(callbackContext)), "");
                    return ToolCallResponse.success(next.getToolCallId(), next.getToolName(), text);
                } catch (ToolExecutionException failure) {
                    toolFailure.set(failure);
                    return ToolCallResponse.of(next.getToolCallId(), next.getToolName(),
                            toolExecutionExceptionProcessor.process(failure));
                } catch (Exception failure) {
                    toolFailure.set(failure);
                    return ToolCallResponse.error(next.getToolCallId(), next.getToolName(), failure);
                }
            }).call(invocation);
        } catch (RuntimeException failure) {
            toolFailure.set(failure);
            String text = failure instanceof ToolExecutionException ? failure.getMessage() : "工具执行失败：" + failure.getMessage();
            result = ToolCallResponse.error(call.id(), call.name(), text);
        }
        // 拦截器可以改写执行参数和结果，回执仍与模型发起的原始调用配对。
        ToolResultPart receipt = new ToolResultPart(call.id(), call.name(), List.of(TextPart.of(result.getResult())),
                result.isError(), null, Map.of());
        long durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        try {
            saveReceipt.accept(receipt, durationMs);
        } catch (RuntimeException storageFailure) {
            afterToolCall(listeners, context, new ToolCallOutcome(request, Status.RECEIPT_WRITE_FAILED, receipt, durationMs, storageFailure));
            throw storageFailure;
        }
        afterToolCall(listeners, context, new ToolCallOutcome(request, Status.RECEIPT_COMMITTED, receipt, durationMs, toolFailure.get()));
        return receipt;
    }

    private void afterToolCall(List<ToolCallLifecycleListener> listeners, ToolContext context, ToolCallOutcome outcome) {
        notifyListeners(listeners, outcome.getRequest(), listener -> listener.afterToolCall(outcome.getRequest(), context, outcome));
    }

    private void notifyListeners(List<ToolCallLifecycleListener> listeners, ToolCallRequestContext request,
            Consumer<ToolCallLifecycleListener> callback) {
        for (ToolCallLifecycleListener listener : listeners) {
            try {
                callback.accept(listener);
            } catch (RuntimeException listenerFailure) {
                log.warn("工具生命周期监听器 {} 处理调用 {} 时失败", listener.getClass().getName(),
                        request.getToolCall().id(), listenerFailure);
            }
        }
    }

    /** 汇集工具与监听器，build 后的配置快照可跨运行安全复用。 */
    public static final class Builder {
        /** 按声明顺序注册的可执行工具。 */
        private List<ToolCallback> toolCallbacks = List.of();
        /** 顺序接收每个工具请求前后通知的监听器。 */
        private List<ToolCallLifecycleListener> toolCallListeners = List.of();
        private ToolExecutionExceptionProcessor toolExecutionExceptionProcessor =
                DefaultToolExecutionExceptionProcessor.builder().alwaysThrow(false).build();

        public Builder() {}

        /** ToolExecutionException 按 Spring AI 的处理器语义生成工具响应。 */
        public synchronized Builder toolExecutionExceptionProcessor(ToolExecutionExceptionProcessor processor) {
            this.toolExecutionExceptionProcessor = processor;
            return this;
        }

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
