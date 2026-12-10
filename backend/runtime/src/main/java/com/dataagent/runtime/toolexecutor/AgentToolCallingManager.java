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

import com.dataagent.model.agent.ToolCallOutcome;
import com.dataagent.model.agent.ToolCallRequestContext;
import com.dataagent.runtime.interceptor.ToolInterceptor;
import com.dataagent.runtime.interceptor.InterceptorChain;
import com.dataagent.tool.chat.ToolControlSignal;
import com.dataagent.tool.chat.AskUserTool;
import com.dataagent.tool.workflow.StartWorkflowTool;
import com.dataagent.model.agent.ToolCallOutcome.Status;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.execution.ToolExecutionException;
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
    public ToolResponseMessage executeToolCalls(ToolCallingChatOptions options, AssistantMessage assistant,
            List<ToolInterceptor> interceptors, ToolCallExecutionContext executionContext, ToolCallLifecycle lifecycle) {
        // 只使用调用方给出的有效回调，本执行器不持有全局工具注册表。
        Map<String, ToolCallback> availableTools = new LinkedHashMap<>();
        for (ToolCallback tool : options.getToolCallbacks()) {
            availableTools.put(tool.getToolDefinition().name(), tool);
        }
        ToolContext context = new ToolContext(options.getToolContext());
        List<ToolCallLifecycleListener> listeners = lifecycle.listeners();
        List<ToolCallRequestContext> requests = assistant.getToolCalls().stream()
                .map(call -> ToolCallRequestContext.from(context, call))
                .toList();
        List<ToolResultPart> receipts = new ArrayList<>(requests.size());
        // 保持模型提交的调用顺序；每个工具单独写回执，不把整个批次当作一个数据库事务。
        for (int index = 0; index < requests.size(); index++) {
            ToolCallRequestContext request = requests.get(index);
            long started = System.nanoTime();
            notifyListeners(listeners, request, listener -> listener.beforeToolCall(request, context));
            try {
                receipts.add(executeAndCommit(request, context, started, interceptors, availableTools, executionContext, lifecycle));
            // 等待和接管不是异常失败；先把触发点前的真实回执交回 ReAct。
            } catch (ToolControlSignal signal) {
                throw new BatchControl(request.getToolCall(), receipts, signal);
            } catch (RuntimeException failure) {
                skipRemaining(listeners, context, requests, index + 1, failure);
                throw failure;
            }
        }
        return ToolResponseMessage.builder().results(receipts).build();
    }

    public static final class BatchControl extends RuntimeException {
        private final AssistantMessage.ToolCall call;
        private final List<ToolResultPart> receipts;

        BatchControl(AssistantMessage.ToolCall call, List<ToolResultPart> receipts, ToolControlSignal signal) {
            super(signal.getMessage(), signal, false, false);
            this.call = call;
            this.receipts = List.copyOf(receipts);
        }

        public AssistantMessage.ToolCall call() { return call; }
        public List<ToolResultPart> receipts() { return receipts; }
        public ToolControlSignal signal() { return (ToolControlSignal) getCause(); }
    }

    private static ToolCallRequest toolRequest(AssistantMessage.ToolCall call, ToolCallExecutionContext executionContext) {
        return ToolCallRequest.builder().toolCall(call)
                .context(executionContext == null ? Map.of() : executionContext.config().metadata())
                .executionContext(executionContext).build();
    }

    private void skipRemaining(List<ToolCallLifecycleListener> listeners, ToolContext context,
            List<ToolCallRequestContext> requests, int first, RuntimeException reason) {
        for (ToolCallRequestContext skipped : requests.subList(first, requests.size())) {
            afterToolCall(listeners, context, new ToolCallOutcome(skipped, Status.SKIPPED_BEFORE_EXECUTION, null, null, reason));
        }
    }

    private ToolResultPart executeAndCommit(ToolCallRequestContext request, ToolContext context, long started,
            List<ToolInterceptor> interceptors, Map<String, ToolCallback> availableTools,
            ToolCallExecutionContext executionContext, ToolCallLifecycle lifecycle) {
        AssistantMessage.ToolCall call = request.getToolCall();
        ToolCallResponse result;
        AtomicReference<Throwable> toolFailure = new AtomicReference<>();
        // 记下真实回调发出的信号，即使拦截器吞掉或包装异常也不会丢失。
        AtomicReference<ToolControlSignal> control = new AtomicReference<>();
        try {
            ToolCallRequest invocation = toolRequest(call, executionContext);
            result = InterceptorChain.chainToolInterceptors(interceptors, next -> {
                // 某次真实调用已产生控制信号，拦截器重试也不能再次调用该工具。
                if (control.get() != null) throw control.get();
                // 身份校验发生在分派这一项时，拦截器可改参数，但不能把普通工具换成控制工具。
                if ((isControlTool(call.name()) || isControlTool(next.getToolName()))
                        && (!call.id().equals(next.getToolCallId()) || !call.name().equals(next.getToolName()))) {
                    return ToolCallResponse.error(call.id(), call.name(), "拦截器不能改变控制工具的身份");
                }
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
                } catch (ToolControlSignal signal) {
                    if (!isControlTool(call.name())) {
                        return ToolCallResponse.error(call.id(), call.name(), "普通工具不能发出控制信号");
                    }
                    control.set(signal);
                    throw signal;
                } catch (ToolExecutionException failure) {
                    toolFailure.set(failure);
                    return ToolCallResponse.of(next.getToolCallId(), next.getToolName(),
                            lifecycle.exceptionProcessor().process(failure));
                } catch (Exception failure) {
                    toolFailure.set(failure);
                    return ToolCallResponse.error(next.getToolCallId(), next.getToolName(), failure);
                }
            }).call(invocation);
        } catch (RuntimeException failure) {
            if (control.get() != null) throw control.get();
            toolFailure.set(failure);
            String text = failure instanceof ToolExecutionException ? failure.getMessage() : "工具执行失败：" + failure.getMessage();
            result = ToolCallResponse.error(call.id(), call.name(), text);
        }
        if (control.get() != null) throw control.get();
        // 拦截器短路返回成功并不代表提问已经暂停或工作流已经绑定。
        if (isControlTool(call.name()) && !result.isError()) {
            result = ToolCallResponse.error(call.id(), call.name(), "控制工具未发出信号");
        }
        // 拦截器可以改写执行参数和结果，回执仍与模型发起的原始调用配对。
        ToolResultPart receipt = new ToolResultPart(call.id(), call.name(), List.of(TextPart.of(result.getResult())),
                result.isError(), null, Map.of());
        long durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        try {
            // 先提交回执，提交成功后才通知监听器该回执已经落库。
            lifecycle.saveReceipt().accept(receipt, durationMs);
        } catch (RuntimeException storageFailure) {
            afterToolCall(lifecycle.listeners(), context, new ToolCallOutcome(request, Status.RECEIPT_WRITE_FAILED, receipt, durationMs, storageFailure));
            throw storageFailure;
        }
        afterToolCall(lifecycle.listeners(), context, new ToolCallOutcome(request, Status.RECEIPT_COMMITTED, receipt, durationMs, toolFailure.get()));
        return receipt;
    }

    private static boolean isControlTool(String name) {
        return AskUserTool.NAME.equals(name) || StartWorkflowTool.NAME.equals(name);
    }

    private void afterToolCall(List<ToolCallLifecycleListener> listeners, ToolContext context, ToolCallOutcome outcome) {
        notifyListeners(listeners, outcome.getRequest(), listener -> listener.afterToolCall(context, outcome));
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
