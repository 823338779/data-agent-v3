package com.dataagent.runtime.toolexecutor;

import com.dataagent.model.agent.AgentLoopState;
import com.dataagent.model.agent.RunContext;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.PendingToolBatch;
import com.dataagent.model.chat.UserAnswer;
import com.dataagent.model.exception.StaleQuestionReplyException;
import com.dataagent.model.exception.ToolScopeChangedException;
import com.dataagent.model.tool.AgentTool;
import com.dataagent.model.tool.AwaitUserInputResult;
import com.dataagent.model.tool.BatchStopSignal;
import com.dataagent.model.tool.StartWorkflowResult;
import com.dataagent.model.tool.StopBatchResult;
import com.dataagent.model.tool.ToolBatchOrigin;
import com.dataagent.model.tool.ToolExecutionResult;
import com.dataagent.model.tool.ToolReceiptResult;
import com.dataagent.model.workflow.WorkflowExecutionResult;
import com.dataagent.runtime.agent.RunExecution;
import com.dataagent.runtime.agent.RunProgress;
import com.dataagent.runtime.agent.RunWorkflowTrack;
import com.dataagent.runtime.helper.ConversationTranscript;
import com.dataagent.runtime.workflow.WorkflowRunner;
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
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.util.Assert;

/** 按原调用顺序提交回执。提问与工作流暂停挂起当前批次，工具执行完后交回模型继续 ReAct。 */
@RequiredArgsConstructor
public final class ToolBatchExecutor {
    private final RunExecution runExecution;
    private final AgentLoopState state;
    private final Map<String, AgentTool> tools;
    private final ToolExecutor executor;
    private final WorkflowRunner workflows;

    public void execute(AssistantMessage reply, ToolCallingChatOptions options) {
        List<String> allowed = options.getToolCallbacks().stream().map(tool -> tool.getToolDefinition().name()).toList();
        Set<String> ids = new HashSet<>();
        for (ToolCall call : reply.getToolCalls()) {
            Assert.hasText(call.id(), "工具调用 ID 不能为空");
            Assert.isTrue("function".equals(call.type()), "仅支持 function 类型的工具调用");
            Assert.isTrue(ids.add(call.id()), "同一批工具调用的 ID 不能重复");
        }
        RunContext context = runExecution.context();
        RunProgress progress = runExecution.progress();
        boolean inWorkflow = runExecution.workflow().inWorkflow();
        int sequence = progress.nextMessageSequence();
        // 工作流子节点实时流已屏蔽思考与正文，公开历史只落库工具调用本身以保证视图一致。
        AssistantMessage persisted = inWorkflow
                ? AssistantMessage.builder().toolCalls(reply.getToolCalls()).build()
                : reply;
        runExecution.persistence().appendAssistant(persisted);
        progress.clearPartialOutput();
        progress.advanceMessageSequence();
        if (!inWorkflow) {
            runExecution.events().modelCompleted(reply.getText());
        }
        ToolBatchOrigin origin = new ToolBatchOrigin(context.runId(), sequence);
        executeRemaining(origin, options, allowed, new ArrayList<>(), null);
    }

    public void resume(ToolCallingChatOptions options, UserAnswer answer) {
        RunProgress progress = runExecution.progress();
        PendingToolBatch pending = state.getPendingToolBatch();
        PendingQuestion question = pending.isWorkflowPause()
                ? runExecution.workflow().requireClaimedForResume(pending.fromWorkflowInstanceId()).pendingQuestion()
                : pending.pendingQuestion();
        boolean hasRemainingToolsAfterAnswer = pending.hasRemainingToolsAfterAnswer();
        if (!hasRemainingToolsAfterAnswer && !question.accepts(answer.questionReply(), answer.answerText())) {
            throw new StaleQuestionReplyException();
        }
        AssistantMessage request = state.lastAssistant();
        ToolCall pausedCall = pending.verifyForResume(request);
        List<ToolCall> calls = request.getToolCalls();
        List<ToolResultPart> receipts = new ArrayList<>(pending.completedReceipts());
        int firstRemaining = hasRemainingToolsAfterAnswer ? receipts.size() : receipts.size() + 1;
        List<ToolCall> remaining = calls.subList(firstRemaining, calls.size());
        List<String> originalAllowed = pending.allowedToolNames();
        List<String> allowed = originalAllowed;
        if (!remaining.isEmpty()) {
            if (originalAllowed == null) {
                throw new ToolScopeChangedException("待答批次缺少有效的原始工具范围");
            }
            for (ToolCall call : remaining) {
                if (originalAllowed.contains(call.name()) && !tools.containsKey(call.name())) {
                    throw new ToolScopeChangedException("待答批次的工具范围已变化：" + call.name());
                }
            }
            allowed = tools.keySet().stream().filter(originalAllowed::contains).toList();
        }

        ToolBatchOrigin origin = pending.origin();
        if (hasRemainingToolsAfterAnswer) {
            state.setPendingToolBatch(null);
            executeRemaining(origin, options, allowed, receipts, null);
            return;
        }
        if (pending.isWorkflowPause()) {
            long started = System.nanoTime();
            WorkflowExecutionResult workflowResult = workflows.resume(runExecution, pending.fromWorkflowInstanceId());
            if (workflowResult.isPaused()) {
                return;
            }
            ToolResultPart receipt = ConversationTranscript.toolResult(pausedCall, workflowResult.result());
            long duration = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            state.setPendingToolBatch(null);
            runExecution.persistence().appendTool(origin, receipt, duration);
            progress.advanceMessageSequence();
            runExecution.events().toolCommitted(progress.modelCallCount(), pausedCall, receipt, duration);
            receipts.add(receipt);
            executeRemaining(origin, options, allowed, receipts, answer.receivedAt());
        } else {
            ToolResultPart reply = ConversationTranscript.toolResult(pausedCall, answer.answerText());
            receipts.add(reply);
            state.setPendingToolBatch(null);
            runExecution.persistence().appendTool(origin, reply, 0);
            progress.advanceMessageSequence();
            if (runExecution.workflow().inWorkflow()) {
                runExecution.events().toolCommitted(progress.modelCallCount(), pausedCall, reply, 0L);
            }
            executeRemaining(origin, options, allowed, receipts, answer.receivedAt());
        }
    }

    private void executeRemaining(ToolBatchOrigin origin, ToolCallingChatOptions options, List<String> allowed,
            List<ToolResultPart> receipts, String receivedAt) {
        RunProgress progress = runExecution.progress();
        RunWorkflowTrack workflowTrack = runExecution.workflow();
        List<ToolCall> calls = state.lastAssistant().getToolCalls();
        Map<String, Object> values = new LinkedHashMap<>(options.getToolContext());
        values.put(AgentTool.MODEL_ITERATION, progress.modelCallCount());
        values.put(AgentTool.ASSISTANT_MESSAGE_SEQUENCE, origin.assistantMessageSequence());
        if (workflowTrack.inWorkflow()) {
            values.put(AgentTool.WORKFLOW_NAME, workflowTrack.runningSnapshot().workflowName());
        }
        ToolContext invocation = new ToolContext(values);
        for (ToolCall call : calls.subList(receipts.size(), calls.size())) {
            BatchStopSignal activeStop = progress.batchStopSignal();
            if (activeStop != null) {
                ToolResultPart skipped = new ToolResultPart(call.id(), call.name(),
                        List.of(TextPart.of(activeStop.skipReason())), true, null,
                        Map.of(ConversationTranscript.TOOL_SKIPPED, "true"));
                runExecution.persistence().appendTool(origin, skipped, 0);
                progress.advanceMessageSequence();
                runExecution.events().toolCommitted(progress.modelCallCount(), call, skipped, 0L);
                receipts.add(skipped);
                continue;
            }
            long started = System.nanoTime();
            int callIteration = progress.modelCallCount();
            runExecution.events().toolStarted(callIteration, call);
            ToolExecutionResult result = invoke(call, allowed, invocation);
            if (result instanceof AwaitUserInputResult waiting) {
                state.setPendingToolBatch(new PendingToolBatch(waiting.pendingQuestion(), receipts, allowed, origin));
                return;
            }
            if (result instanceof StartWorkflowResult start) {
                WorkflowExecutionResult workflowResult = workflows.start(runExecution, start, latestUserInput());
                if (workflowResult.isPaused()) {
                    state.setPendingToolBatch(new PendingToolBatch(null, receipts, allowed,
                            origin, workflowResult.workflowInstanceId()));
                    return;
                }
                ToolResultPart receipt = ConversationTranscript.toolResult(call, workflowResult.result());
                long duration = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
                runExecution.persistence().appendTool(origin, receipt, duration);
                progress.advanceMessageSequence();
                runExecution.events().toolCommitted(callIteration, call, receipt, duration);
                receipts.add(receipt);
                continue;
            }
            if (result instanceof StopBatchResult stopped) {
                ToolResultPart receipt = stopped.receipt();
                long duration = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
                runExecution.persistence().appendTool(origin, receipt, duration);
                progress.advanceMessageSequence();
                runExecution.events().toolCommitted(callIteration, call, receipt, duration);
                receipts.add(receipt);
                if (workflowTrack.inWorkflow()) {
                    state.setStopCode(stopped.signal().stopCode());
                }
                progress.stopBatch(stopped.signal());
                continue;
            }

            ToolResultPart receipt = ((ToolReceiptResult) result).receipt();
            long duration = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            runExecution.persistence().appendTool(origin, receipt, duration);
            progress.advanceMessageSequence();
            runExecution.events().toolCommitted(callIteration, call, receipt, duration);
            receipts.add(receipt);
        }
        state.insertToolResponse(ToolResponseMessage.builder().results(receipts)
                .metadata(receivedAt == null ? Map.of() : Map.of("receivedAt", receivedAt)).build());
    }

    private String latestUserInput() {
        AssistantMessage batch = state.lastAssistant();
        return state.messages().stream()
                .takeWhile(message -> message != batch)
                .filter(UserMessage.class::isInstance)
                .reduce((previous, latest) -> latest)
                .map(Message::getText)
                .orElse("");
    }

    private ToolExecutionResult invoke(ToolCall call, List<String> allowed, ToolContext invocation) {
        if (!allowed.contains(call.name())) {
            return new ToolReceiptResult(new ToolResultPart(call.id(), call.name(),
                    List.of(TextPart.of("Error: 工具未提供或无权调用：" + call.name())), true, null, Map.of()));
        }
        return executor.invoke(state, tools.get(call.name()), call, invocation);
    }
}
