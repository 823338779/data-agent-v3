package com.dataagent.runtime.toolexecutor;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.ObjLongConsumer;

import com.dataagent.model.agent.ToolCallOutcome;
import com.dataagent.model.agent.ToolCallRequestContext;
import com.dataagent.runtime.interceptor.ToolInterceptor;
import com.dataagent.runtime.interceptor.InterceptorChain;
import com.dataagent.runtime.interceptor.ToolCallHandler;
import com.dataagent.tool.chat.AskUserTool;
import com.dataagent.tool.chat.UserInputRequired;
import com.dataagent.model.agent.ToolCallOutcome.Status;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.execution.ToolExecutionException;
import org.springframework.ai.tool.execution.ToolExecutionExceptionProcessor;
import org.springframework.util.Assert;
import org.springframework.util.StringUtils;

/** 只执行调用方提供的工具批次，不持有 Agent 或运行配置。 */
@Slf4j
public final class AgentToolCallingManager {
    public AgentToolCallingManager() {}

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

    /** 按模型顺序执行当前有效工具，生命周期依赖由调用方逐批传入。 */
    public ToolExecutionResult executeToolCalls(Prompt prompt, ChatResponse response, List<ToolInterceptor> interceptors,
            ToolCallExecutionContext executionContext, ToolCallLifecycle lifecycle) {
        ToolCallingChatOptions options = (ToolCallingChatOptions) prompt.getOptions();
        Map<String, ToolCallback> availableTools = new LinkedHashMap<>();
        for (ToolCallback tool : options.getToolCallbacks()) {
            availableTools.put(tool.getToolDefinition().name(), tool);
        }
        ToolContext context = new ToolContext(options.getToolContext());
        List<ToolCallLifecycleListener> listeners = lifecycle.listeners();
        AssistantMessage assistant = response.getResult().getOutput();
        List<ToolCallRequestContext> requests = assistant.getToolCalls().stream()
                .map(call -> ToolCallRequestContext.from(context, call))
                .toList();
        List<ToolResultPart> receipts = new ArrayList<>(requests.size());
        for (int index = 0; index < requests.size(); index++) {
            ToolCallRequestContext request = requests.get(index);
            long started = System.nanoTime();
            notifyListeners(listeners, request, listener -> listener.beforeToolCall(request, context));
            try {
                receipts.add(executeAndCommit(request, context, started, lifecycle.saveReceipt(), listeners, interceptors,
                        availableTools, executionContext, lifecycle.exceptionProcessor()));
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
            ToolCallExecutionContext executionContext, ToolExecutionExceptionProcessor exceptionProcessor) {
        AssistantMessage.ToolCall call = request.getToolCall();
        ToolCallResponse result;
        AtomicReference<Throwable> toolFailure = new AtomicReference<>();
        try {
            ToolCallRequest invocation = toolRequest(call, executionContext);
            result = InterceptorChain.chainToolInterceptors(interceptors, next -> {
                ToolCallback tool = availableTools.get(next.getToolName());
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
                            exceptionProcessor.process(failure));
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

}
