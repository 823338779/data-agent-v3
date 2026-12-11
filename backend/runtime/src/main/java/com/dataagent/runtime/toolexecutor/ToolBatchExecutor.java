package com.dataagent.runtime.toolexecutor;

import com.dataagent.model.tool.AwaitingUserInputToolBatch;
import com.dataagent.model.tool.CompletedToolBatch;
import com.dataagent.model.tool.CompletionStatus;
import com.dataagent.model.tool.ToolBatchOutcome;
import com.dataagent.model.tool.ToolCallLifecycle;
import com.dataagent.model.tool.ToolCallLifecycleListener;
import com.dataagent.model.tool.ToolCallOutcome;
import com.dataagent.model.tool.ToolInvocation;
import com.dataagent.model.tool.WorkflowHandoffToolBatch;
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
import com.dataagent.model.agent.AgentState;
import com.dataagent.runtime.interceptor.InterceptorChain;
import com.dataagent.runtime.interceptor.ToolInterceptor;
import com.dataagent.tool.chat.AskUserTool;
import com.dataagent.tool.workflow.StartWorkflowTool;
import com.dataagent.model.workflow.StartWorkflowArguments;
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
        // 记录已出现的调用 ID，防止模型在同一批次内生成重复 ID 导致回执无法配对。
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
        // 预先把每条工具调用包装成 ToolInvocation，便于异常时通知后续未执行的调用为已跳过。
        List<ToolInvocation> invocations = calls.stream()
                .map(call -> new ToolInvocation(call, runContext, state))
                .toList();
        // 按执行顺序收集本批次已正式提交的回执。
        List<ToolResultPart> receipts = new ArrayList<>(invocations.size());

        for (int index = 0; index < invocations.size(); index++) {
            ToolInvocation invocation = invocations.get(index);
            AssistantMessage.ToolCall call = invocation.toolCall();
            // 记录单条工具执行的起始纳秒时间用于统计耗时。
            long startedAtNanos = System.nanoTime();
            // 通知所有监听器该工具即将开始执行。
            notifyListeners(listeners, invocation, listener -> listener.beforeToolCall(invocation));

            ToolCallback tool = availableTools.get(call.name());
            // 内置控制工具 1：ask_user —— 解析合法后直接返回待答控制信号，暂停后续工具执行。
            if (tool instanceof AskUserTool askUserTool) {
                try {
                    PendingQuestion question = askUserTool.parseQuestion(call.id(), call.arguments());
                    return new AwaitingUserInputToolBatch(call, question, receipts);
                } catch (RuntimeException parseFailure) {
                    // 参数解析失败时不中断整轮，提交错误回执让模型自我修正。
                    ToolResultPart errorReceipt = errorResult(call.id(), call.name(), parseFailure);
                    receipts.add(commitReceipt(invocation, errorReceipt, startedAtNanos, parseFailure, lifecycle, invocations, index));
                    continue;
                }
            }
            // 内置控制工具 2：startWorkFlow —— 解析合法后直接返回工作流交接信号。
            if (tool instanceof StartWorkflowTool startWorkflowTool) {
                try {
                    StartWorkflowArguments selection = startWorkflowTool.parseSelection(call.arguments());
                    return new WorkflowHandoffToolBatch(call, selection.workflowName(), selection.confirmedRequest(), receipts);
                } catch (RuntimeException parseFailure) {
                    // 参数解析失败时提交错误回执让模型重试。
                    ToolResultPart errorReceipt = errorResult(call.id(), call.name(), parseFailure);
                    receipts.add(commitReceipt(invocation, errorReceipt, startedAtNanos, parseFailure, lifecycle, invocations, index));
                    continue;
                }
            }

            // 普通工具：通过工具拦截器链执行并捕获底层失败原因（如有）供监听器记录。
            AtomicReference<Throwable> toolFailure = new AtomicReference<>();
            ToolResultPart result = executeRegularTool(invocation, availableTools, interceptors, lifecycle, toolFailure);
            // 拦截器可以改写执行参数和结果，回执仍与模型发起的原始调用配对。
            ToolResultPart receipt = new ToolResultPart(
                    call.id(), call.name(), result.content(), result.isError(), result.payload(), result.attributes());
            // 逐条将回执写入存储并触发 afterToolCall 通知。
            receipts.add(commitReceipt(invocation, receipt, startedAtNanos, toolFailure.get(), lifecycle, invocations, index));
        }

        // 整批工具全部顺利执行并提交回执。
        return new CompletedToolBatch(receipts);
    }

    /** 通过工具拦截器链执行单个普通工具，并将业务或执行异常收敛为 ToolResultPart。 */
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
                // 若拦截器把工具名改成了未注册工具，返回错误回执。
                if (target == null) {
                    IllegalArgumentException failure = new IllegalArgumentException("工具未注册：" + nextCall.name());
                    toolFailure.set(failure);
                    return errorResult(nextCall.id(), nextCall.name(), failure);
                }
                // 空参数兜底为空 JSON 对象，兼容无参工具的 JSON 反序列化。
                String argumentsJson = StringUtils.hasText(nextCall.arguments()) ? nextCall.arguments() : "{}";
                // 重试拦截器再次进入内层前清空上次记录的失败异常。
                toolFailure.set(null);
                try {
                    // 调用真实工具回调并把 null 返回值归一化为空字符串。
                    String text = Objects.toString(target.call(argumentsJson, interceptedInvocation.runContext().toSpringToolContext()), "");
                    return successResult(nextCall.id(), nextCall.name(), text);
                } catch (ToolExecutionException failure) {
                    // Spring AI 标准工具异常交由异常处理器决定转为回执文本还是继续上抛。
                    toolFailure.set(failure);
                    return successResult(nextCall.id(), nextCall.name(),
                            lifecycle.exceptionProcessor().process(failure));
                } catch (Exception failure) {
                    // 其他未预期异常统一转为带 Error 前缀的错误回执交回模型处理。
                    toolFailure.set(failure);
                    return errorResult(nextCall.id(), nextCall.name(), failure);
                }
            }).call(invocation);
        } catch (RuntimeException failure) {
            // 拦截器本身抛出的运行时异常同样收敛为错误回执，不直接崩溃整轮对话。
            toolFailure.set(failure);
            String text = failure instanceof ToolExecutionException ? failure.getMessage() : "工具执行失败：" + failure.getMessage();
            return errorResult(call.id(), call.name(), text);
        }
    }

    /** 将单条工具回执落盘并通知监听器；落盘失败时把批次内剩余调用标记为跳过并向上抛出存储异常。 */
    private ToolResultPart commitReceipt(
            ToolInvocation invocation,
            ToolResultPart receipt,
            long startedAtNanos,
            Throwable toolFailure,
            ToolCallLifecycle lifecycle,
            List<ToolInvocation> invocations,
            int index) {
        // 计算从开始执行到准备落库的耗时（毫秒）。
        long durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAtNanos);
        try {
            // 持久化当前工具回执。
            lifecycle.receiptWriter().accept(receipt, durationMs);
        } catch (RuntimeException storageFailure) {
            // 写入失败：先通知当前调用为 RECEIPT_WRITE_FAILED，再通知后续所有调用为 SKIPPED_BEFORE_EXECUTION。
            afterToolCall(lifecycle.listeners(),
                    new ToolCallOutcome(invocation, CompletionStatus.RECEIPT_WRITE_FAILED, receipt, durationMs, storageFailure));
            skipRemaining(lifecycle.listeners(), invocations, index + 1, storageFailure);
            throw storageFailure;
        }
        // 写入成功：通知监听器当前调用已正式提交。
        afterToolCall(lifecycle.listeners(),
                new ToolCallOutcome(invocation, CompletionStatus.RECEIPT_COMMITTED, receipt, durationMs, toolFailure));
        return receipt;
    }

    /** 通知批次中从 firstSkippedIndex 起尚未开始执行的调用已被跳过。 */
    private void skipRemaining(List<ToolCallLifecycleListener> listeners,
            List<ToolInvocation> invocations, int firstSkippedIndex, RuntimeException reason) {
        for (ToolInvocation skipped : invocations.subList(firstSkippedIndex, invocations.size())) {
            afterToolCall(listeners, new ToolCallOutcome(skipped, CompletionStatus.SKIPPED_BEFORE_EXECUTION, null, null, reason));
        }
    }

    /** 构造一条成功的纯文本工具回执分片。 */
    private static ToolResultPart successResult(String toolCallId, String toolName, String text) {
        return new ToolResultPart(toolCallId, toolName, List.of(TextPart.of(text)), false, null, Map.of());
    }

    /** 构造一条带 Error: 前缀且 isError=true 的工具错误回执分片。 */
    private static ToolResultPart errorResult(String toolCallId, String toolName, String message) {
        return new ToolResultPart(toolCallId, toolName, List.of(TextPart.of("Error: " + message)), true, null, Map.of());
    }

    /** 从异常对象提取错误信息并构造错误回执分片。 */
    private static ToolResultPart errorResult(String toolCallId, String toolName, Throwable cause) {
        String message = cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage();
        return errorResult(toolCallId, toolName, message);
    }

    /** 分发单次工具调用的结束结果给所有监听器。 */
    private void afterToolCall(List<ToolCallLifecycleListener> listeners, ToolCallOutcome outcome) {
        notifyListeners(listeners, outcome.invocation(), listener -> listener.afterToolCall(outcome));
    }

    /** 依次调用所有监听器并隔离单个监听器的异常，避免观察者故障阻断工具执行主流程。 */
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
