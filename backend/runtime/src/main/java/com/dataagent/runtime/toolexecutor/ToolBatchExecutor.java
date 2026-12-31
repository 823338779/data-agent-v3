package com.dataagent.runtime.toolexecutor;

import com.dataagent.model.agent.AgentLoopState;
import com.dataagent.model.agent.ReactRunResult;
import com.dataagent.model.agent.ReactRunScope;
import com.dataagent.model.agent.RunContext;
import com.dataagent.model.chat.PendingToolBatch;
import com.dataagent.model.tool.AgentTool;
import com.dataagent.model.tool.AwaitUserInputResult;
import com.dataagent.model.tool.BatchStopSignal;
import com.dataagent.model.tool.StartWorkflowResult;
import com.dataagent.model.tool.StopBatchResult;
import com.dataagent.model.tool.ToolBatchOrigin;
import com.dataagent.model.tool.ToolExecutionResult;
import com.dataagent.model.tool.ToolReceiptResult;
import com.dataagent.runtime.agent.RunExecution;
import com.dataagent.runtime.agent.RunProgress;
import com.dataagent.runtime.helper.ConversationTranscript;
import com.dataagent.tool.workflow.StartWorkflowTool;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.util.Assert;

/** 按原调用顺序执行工具批次。遇到中断型工具（ask_user 或 startWorkFlow）即挂起等待用户答复，确认后交接工作流或回填回执跳过同批尾部调用。 */
@RequiredArgsConstructor
public final class ToolBatchExecutor {
    public static final String INTERRUPTED_SKIP_REASON = "因前序工具中断了本批次，本调用未执行，请结合最新结果决定是否重新调用";

    private final RunExecution runExecution;
    private final AgentLoopState state;
    private final Map<String, AgentTool> tools;
    private final ToolExecutor executor;
    private final ReactRunScope scope;

    public ReactRunResult execute(AssistantMessage reply, ToolCallingChatOptions options) {
        List<String> allowed = options.getToolCallbacks().stream().map(tool -> tool.getToolDefinition().name()).toList();
        Set<String> ids = new HashSet<>();
        for (ToolCall call : reply.getToolCalls()) {
            Assert.hasText(call.id(), "工具调用 ID 不能为空");
            Assert.isTrue("function".equals(call.type()), "仅支持 function 类型的工具调用");
            Assert.isTrue(ids.add(call.id()), "同一批工具调用的 ID 不能重复");
        }
        RunContext context = runExecution.runContext();
        RunProgress progress = runExecution.progress();
        int sequence = progress.nextMessageSequence();
        // 工作流子节点实时流已屏蔽思考与正文，公开历史只落库工具调用本身以保证视图一致。
        AssistantMessage persisted = scope.inWorkflow()
                ? AssistantMessage.builder().toolCalls(reply.getToolCalls()).build()
                : reply;
        runExecution.persistence().recordAssistantToolRequest(persisted);
        progress.clearPartialOutput();
        progress.advanceMessageSequence();
        if (scope.isRoot()) {
            runExecution.events().modelCompleted(reply.getText());
        }
        ToolBatchOrigin origin = new ToolBatchOrigin(context.runId(), sequence);
        return executeCalls(origin, options, allowed);
    }

    /** 恢复待用户回复的工具批次：startWorkFlow 确认则交接工作流，未确认或普通 ask_user 则回填回执并跳过同批尾部调用。 */
    public ReactRunResult resumePausedBatch(String answerText) {
        PendingToolBatch pending = state.getPendingToolBatch();
        ToolCall pausedCall = pending.pausedToolCall(state.lastAssistant());
        int modelIteration = runExecution.progress().modelCallCount();
        if (StartWorkflowTool.NAME.equals(pausedCall.name())) {
            if (StartWorkflowTool.isConfirmed(answerText)) {
                AgentTool registered = tools.get(StartWorkflowTool.NAME);
                if (!(registered instanceof StartWorkflowTool startTool)) {
                    ToolResultPart error = new ToolResultPart(pausedCall.id(), pausedCall.name(),
                            List.of(TextPart.of("Error: 工具未提供或无权调用：" + pausedCall.name())), true, null, Map.of());
                    finishPausedBatch(pending, pausedCall, error, 0L, true, modelIteration);
                    return ReactRunResult.finished();
                }
                StartWorkflowResult handoff = startTool.resolveConfirmed(pausedCall.arguments());
                state.setPendingToolBatch(PendingToolBatch.awaitingToolResult(pending.completedReceipts(), pending.origin()));
                return ReactRunResult.handoff(handoff);
            }
            ToolResultPart rejected = ConversationTranscript.toolResult(pausedCall, "用户未允许进入工作流，用户回复：" + answerText);
            finishPausedBatch(pending, pausedCall, rejected, 0L, true, modelIteration);
            return ReactRunResult.finished();
        }
        ToolResultPart reply = ConversationTranscript.toolResult(pausedCall, answerText);
        finishPausedBatch(pending, pausedCall, reply, 0L, scope.inWorkflow(), modelIteration);
        return ReactRunResult.finished();
    }

    /** 完成工作流交接：回填 startWorkFlow 工具回执并跳过同批尾部未执行工具，交回主模型总结。 */
    public void completeWorkflowCall(String workflowResult, long durationMs, int callModelIteration) {
        PendingToolBatch pending = state.getPendingToolBatch();
        ToolCall pausedCall = pending.pausedToolCall(state.lastAssistant());
        ToolResultPart receipt = ConversationTranscript.toolResult(pausedCall, workflowResult);
        finishPausedBatch(pending, pausedCall, receipt, durationMs, true, callModelIteration);
    }

    private ReactRunResult executeCalls(ToolBatchOrigin origin, ToolCallingChatOptions options, List<String> allowed) {
        RunProgress progress = runExecution.progress();
        List<ToolCall> calls = state.lastAssistant().getToolCalls();
        Map<String, Object> values = new LinkedHashMap<>(options.getToolContext());
        values.put(AgentTool.MODEL_ITERATION, progress.modelCallCount());
        values.put(AgentTool.ASSISTANT_MESSAGE_SEQUENCE, origin.assistantMessageSequence());
        if (scope.inWorkflow()) {
            values.put(AgentTool.WORKFLOW_NAME, scope.workflowName());
        }
        ToolContext invocation = new ToolContext(values);
        List<ToolResultPart> receipts = new ArrayList<>();
        for (ToolCall call : calls) {
            BatchStopSignal activeStop = progress.batchStopSignal();
            if (activeStop != null) {
                ToolResultPart skipped = skippedReceipt(call, activeStop.skipReason());
                commitReceipt(origin, progress.modelCallCount(), call, skipped, 0L, true);
                receipts.add(skipped);
                continue;
            }
            long started = System.nanoTime();
            int callIteration = progress.modelCallCount();
            runExecution.events().toolStarted(callIteration, call);
            ToolExecutionResult result = invoke(call, allowed, invocation);
            if (result instanceof AwaitUserInputResult waiting) {
                state.setPendingToolBatch(PendingToolBatch.awaitingUserAnswer(waiting.pendingQuestion(), receipts, origin));
                return ReactRunResult.finished();
            }
            if (result instanceof StopBatchResult stopped) {
                ToolResultPart receipt = stopped.receipt();
                long duration = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
                commitReceipt(origin, callIteration, call, receipt, duration, true);
                receipts.add(receipt);
                if (scope.inWorkflow()) {
                    state.setStopCode(stopped.signal().stopCode());
                }
                progress.stopBatch(stopped.signal());
                continue;
            }
            ToolResultPart receipt = ((ToolReceiptResult) result).receipt();
            long duration = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            commitReceipt(origin, callIteration, call, receipt, duration, true);
            receipts.add(receipt);
        }
        state.insertToolResponse(ToolResponseMessage.builder().results(receipts).build());
        return ReactRunResult.finished();
    }

    private void finishPausedBatch(PendingToolBatch pending, ToolCall pausedCall, ToolResultPart pausedReceipt,
            long durationMs, boolean emitCommittedEvent, int modelIteration) {
        ToolBatchOrigin origin = pending.origin();
        List<ToolCall> calls = state.lastAssistant().getToolCalls();
        List<ToolResultPart> receipts = new ArrayList<>(pending.completedReceipts());

        state.setPendingToolBatch(null);
        commitReceipt(origin, modelIteration, pausedCall, pausedReceipt, durationMs, emitCommittedEvent);
        receipts.add(pausedReceipt);

        for (ToolCall trailing : calls.subList(receipts.size(), calls.size())) {
            ToolResultPart skipped = skippedReceipt(trailing, INTERRUPTED_SKIP_REASON);
            commitReceipt(origin, modelIteration, trailing, skipped, 0L, true);
            receipts.add(skipped);
        }
        state.insertToolResponse(ToolResponseMessage.builder().results(receipts).build());
    }

    private void commitReceipt(ToolBatchOrigin origin, int modelIteration, ToolCall call,
            ToolResultPart receipt, long durationMs, boolean emitCommittedEvent) {
        runExecution.persistence().recordToolReceipt(origin, receipt, durationMs);
        runExecution.progress().advanceMessageSequence();
        if (emitCommittedEvent) {
            runExecution.events().toolCommitted(modelIteration, call, receipt, durationMs);
        }
    }

    private static ToolResultPart skippedReceipt(ToolCall call, String reason) {
        return new ToolResultPart(call.id(), call.name(),
                List.of(TextPart.of(reason)), true, null,
                Map.of(ConversationTranscript.TOOL_SKIPPED, "true"));
    }

    private ToolExecutionResult invoke(ToolCall call, List<String> allowed, ToolContext invocation) {
        if (!allowed.contains(call.name())) {
            return new ToolReceiptResult(new ToolResultPart(call.id(), call.name(),
                    List.of(TextPart.of("Error: 工具未提供或无权调用：" + call.name())), true, null, Map.of()));
        }
        return executor.invoke(state, tools.get(call.name()), call, invocation);
    }
}
