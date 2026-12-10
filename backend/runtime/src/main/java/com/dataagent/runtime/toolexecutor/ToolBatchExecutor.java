package com.dataagent.runtime.toolexecutor;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import com.dataagent.model.agent.AgentRunContext;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.runtime.agent.AgentState;
import com.dataagent.runtime.interceptor.InterceptorChain;
import com.dataagent.runtime.interceptor.ToolInterceptor;
import com.dataagent.runtime.toolexecutor.ToolCallOutcome.CompletionStatus;
import com.dataagent.tool.chat.AskUserTool;
import com.dataagent.tool.workflow.StartWorkflowTool;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.execution.ToolExecutionException;
import org.springframework.util.Assert;
import org.springframework.util.StringUtils;

/** 按模型顺序执行工具批次，内置控制工具直接返回显式控制结果，普通工具走拦截器链并逐条提交回执。 */
@Slf4j
public final class ToolBatchExecutor {

    /** 整批校验先于助手消息落库和任何工具副作用。 */
    public void validateToolCalls(AssistantMessage assistant) {
        HashSet<String> toolCallIds = new HashSet<>();
        for (AssistantMessage.ToolCall call : assistant.getToolCalls()) {
            Assert.hasText(call.id(), "工具调用 ID 不能为空");
            Assert.hasText(call.name(), "工具调用名称不能为空");
            Assert.isTrue("function".equals(call.type()), "仅支持 function 类型的工具调用");
            Assert.isTrue(toolCallIds.add(call.id()), "同一批工具调用的 ID 不能重复");
        }
    }

    /** 按顺序执行工具调用；遇到内置控制工具立即返回显式结果，否则逐条落库回执。 */
    public ToolBatchOutcome executeBatch(
            List<AssistantMessage.ToolCall> calls,
            Map<String, ToolCallback> availableTools,
            List<ToolInterceptor> interceptors,
            AgentRunContext runContext,
            AgentState state,
            ToolCallLifecycle lifecycle) {
        List<ToolCallLifecycleListener> listeners = lifecycle.listeners();
        List<ToolInvocation> invocations = calls.stream()
                .map(call -> new ToolInvocation(call, runContext, state))
                .toList();
        List<ToolResultPart> receipts = new ArrayList<>(invocations.size());

        for (int index = 0; index < invocations.size(); index++) {
            ToolInvocation invocation = invocations.get(index);
            AssistantMessage.ToolCall call = invocation.toolCall();
            long startedAtNanos = System.nanoTime();
            notifyListeners(listeners, invocation, listener -> listener.beforeToolCall(invocation));

            ToolCallback tool = availableTools.get(call.name());
            if (tool instanceof AskUserTool askUserTool) {
                try {
                    PendingQuestion question = askUserTool.parseQuestion(call.id(), call.arguments());
                    return new ToolBatchOutcome.AwaitingUserInput(call, question, receipts);
                } catch (RuntimeException parseFailure) {
                    ToolResultPart errorReceipt = errorResult(call.id(), call.name(), parseFailure);
                    receipts.add(commitReceipt(invocation, errorReceipt, startedAtNanos, parseFailure, lifecycle, invocations, index));
                    continue;
                }
            }
            if (tool instanceof StartWorkflowTool startWorkflowTool) {
                try {
                    StartWorkflowTool.StartWorkflowArguments selection = startWorkflowTool.parseSelection(call.arguments());
                    return new ToolBatchOutcome.WorkflowHandoff(call, selection.workflowName(), selection.confirmedRequest(), receipts);
                } catch (RuntimeException parseFailure) {
                    ToolResultPart errorReceipt = errorResult(call.id(), call.name(), parseFailure);
                    receipts.add(commitReceipt(invocation, errorReceipt, startedAtNanos, parseFailure, lifecycle, invocations, index));
                    continue;
                }
            }

            AtomicReference<Throwable> toolFailure = new AtomicReference<>();
            ToolResultPart result = executeRegularTool(invocation, availableTools, interceptors, lifecycle, toolFailure);
            // 拦截器可以改写执行参数和结果，回执仍与模型发起的原始调用配对。
            ToolResultPart receipt = new ToolResultPart(
                    call.id(), call.name(), result.content(), result.isError(), result.payload(), result.attributes());
            receipts.add(commitReceipt(invocation, receipt, startedAtNanos, toolFailure.get(), lifecycle, invocations, index));
        }

        return new ToolBatchOutcome.Completed(receipts);
    }

    private ToolResultPart executeRegularTool(
            ToolInvocation invocation,
            Map<String, ToolCallback> availableTools,
            List<ToolInterceptor> interceptors,
            ToolCallLifecycle lifecycle,
            AtomicReference<Throwable> toolFailure) {
        AssistantMessage.ToolCall call = invocation.toolCall();
        try {
            return InterceptorChain.chainToolInterceptors(interceptors, interceptedInvocation -> {
                AssistantMessage.ToolCall nextCall = interceptedInvocation.toolCall();
                ToolCallback target = availableTools.get(nextCall.name());
                if (target == null) {
                    IllegalArgumentException failure = new IllegalArgumentException("工具未注册：" + nextCall.name());
                    toolFailure.set(failure);
                    return errorResult(nextCall.id(), nextCall.name(), failure);
                }
                String argumentsJson = StringUtils.hasText(nextCall.arguments()) ? nextCall.arguments() : "{}";
                toolFailure.set(null);
                try {
                    String text = Objects.toString(target.call(argumentsJson, interceptedInvocation.runContext().toSpringToolContext()), "");
                    return successResult(nextCall.id(), nextCall.name(), text);
                } catch (ToolExecutionException failure) {
                    toolFailure.set(failure);
                    return successResult(nextCall.id(), nextCall.name(),
                            lifecycle.exceptionProcessor().process(failure));
                } catch (Exception failure) {
                    toolFailure.set(failure);
                    return errorResult(nextCall.id(), nextCall.name(), failure);
                }
            }).call(invocation);
        } catch (RuntimeException failure) {
            toolFailure.set(failure);
            String text = failure instanceof ToolExecutionException ? failure.getMessage() : "工具执行失败：" + failure.getMessage();
            return errorResult(call.id(), call.name(), text);
        }
    }

    private ToolResultPart commitReceipt(
            ToolInvocation invocation,
            ToolResultPart receipt,
            long startedAtNanos,
            Throwable toolFailure,
            ToolCallLifecycle lifecycle,
            List<ToolInvocation> invocations,
            int index) {
        long durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAtNanos);
        try {
            lifecycle.receiptWriter().accept(receipt, durationMs);
        } catch (RuntimeException storageFailure) {
            afterToolCall(lifecycle.listeners(),
                    new ToolCallOutcome(invocation, CompletionStatus.RECEIPT_WRITE_FAILED, receipt, durationMs, storageFailure));
            skipRemaining(lifecycle.listeners(), invocations, index + 1, storageFailure);
            throw storageFailure;
        }
        afterToolCall(lifecycle.listeners(),
                new ToolCallOutcome(invocation, CompletionStatus.RECEIPT_COMMITTED, receipt, durationMs, toolFailure));
        return receipt;
    }

    private void skipRemaining(List<ToolCallLifecycleListener> listeners,
            List<ToolInvocation> invocations, int firstSkippedIndex, RuntimeException reason) {
        for (ToolInvocation skipped : invocations.subList(firstSkippedIndex, invocations.size())) {
            afterToolCall(listeners, new ToolCallOutcome(skipped, CompletionStatus.SKIPPED_BEFORE_EXECUTION, null, null, reason));
        }
    }

    private static ToolResultPart successResult(String toolCallId, String toolName, String text) {
        return new ToolResultPart(toolCallId, toolName, List.of(TextPart.of(text)), false, null, Map.of());
    }

    private static ToolResultPart errorResult(String toolCallId, String toolName, String message) {
        return new ToolResultPart(toolCallId, toolName, List.of(TextPart.of("Error: " + message)), true, null, Map.of());
    }

    private static ToolResultPart errorResult(String toolCallId, String toolName, Throwable cause) {
        String message = cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage();
        return errorResult(toolCallId, toolName, message);
    }

    private void afterToolCall(List<ToolCallLifecycleListener> listeners, ToolCallOutcome outcome) {
        notifyListeners(listeners, outcome.invocation(), listener -> listener.afterToolCall(outcome));
    }

    private void notifyListeners(List<ToolCallLifecycleListener> listeners, ToolInvocation invocation,
            Consumer<ToolCallLifecycleListener> callback) {
        for (ToolCallLifecycleListener listener : listeners) {
            try {
                callback.accept(listener);
            } catch (RuntimeException listenerFailure) {
                log.warn("工具生命周期监听器 {} 处理调用 {} 时失败", listener.getClass().getName(),
                        invocation.toolCall().id(), listenerFailure);
            }
        }
    }
}
