package com.dataagent.runtime.toolexecutor;

import com.dataagent.model.agent.AgentState;
import com.dataagent.model.chat.PendingToolBatch;
import com.dataagent.model.chat.UserAnswer;
import com.dataagent.model.exception.StaleQuestionReplyException;
import com.dataagent.model.exception.ToolScopeChangedException;
import com.dataagent.model.tool.AgentTool;
import com.dataagent.model.tool.AwaitUserInputResult;
import com.dataagent.model.tool.ToolBatchOrigin;
import com.dataagent.model.tool.ToolExecutionResult;
import com.dataagent.model.tool.ToolReceiptResult;
import com.dataagent.model.tool.WorkflowHandoffResult;
import com.dataagent.model.workflow.WorkflowHandoff;
import com.dataagent.runtime.agent.RunExecution;
import com.dataagent.runtime.agent.RunState;
import com.dataagent.runtime.helper.ConversationTranscript;
import com.dataagent.tool.memory.MemoryTool;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.util.Assert;

/** 按原调用顺序提交回执。提问暂停，工作流接管，其他工具执行完再交回模型。 */
@RequiredArgsConstructor
public final class ToolBatchExecutor {
    private final RunExecution run;
    private final AgentState state;
    private final Map<String, AgentTool> tools;
    private final ToolExecutor executor;

    public WorkflowHandoff execute(AssistantMessage reply, ToolCallingChatOptions options) {
        List<String> allowed = options.getToolCallbacks().stream().map(tool -> tool.getToolDefinition().name()).toList();
        // 必须在写入助手消息和执行第一个工具之前校验整批。
        Set<String> ids = new HashSet<>();
        for (ToolCall call : reply.getToolCalls()) {
            Assert.hasText(call.id(), "工具调用 ID 不能为空");
            Assert.isTrue("function".equals(call.type()), "仅支持 function 类型的工具调用");
            Assert.isTrue(ids.add(call.id()), "同一批工具调用的 ID 不能重复");
            Assert.isTrue(allowed.contains(call.name()) || deniedWorkflowWrite(call),
                    () -> "工具批次包含未提供的工具：" + call.name());
        }
        RunState runState = run.state();
        int sequence = runState.nextSequence();
        run.persistence().appendAssistant(runState, reply);
        runState.clearPartialText();
        runState.advanceSequence();
        if (!runState.inWorkflow()) run.events().modelCompleted(runState.modelIteration(), reply.getText());
        ToolBatchOrigin origin = new ToolBatchOrigin(runState.runId(), sequence);
        return executeRemaining(origin, options, allowed, new ArrayList<>(), null);
    }

    public WorkflowHandoff resume(ToolCallingChatOptions options, UserAnswer answer) {
        RunState runState = run.state();
        PendingToolBatch pending = state.getPendingToolBatch();
        if (!pending.pendingQuestion().accepts(answer.questionReply(), answer.answerText())) {
            throw new StaleQuestionReplyException();
        }
        AssistantMessage request = state.lastAssistant();
        pending.verifyAgainst(request);
        List<ToolCall> calls = request.getToolCalls();
        List<ToolResultPart> receipts = new ArrayList<>(pending.completedReceipts());
        ToolCall question = calls.get(receipts.size());
        List<ToolCall> remaining = calls.subList(receipts.size() + 1, calls.size());
        List<String> allowed = pending.allowedToolNames();
        if (!remaining.isEmpty()) {
            if (allowed == null) throw new ToolScopeChangedException("待答批次缺少有效的原始工具范围");
            allowed = tools.keySet().stream().filter(allowed::contains).toList();
            for (ToolCall call : remaining) {
                if (!allowed.contains(call.name()) && !deniedWorkflowWrite(call)) {
                    throw new ToolScopeChangedException("待答批次的工具范围已变化：" + call.name());
                }
            }
        }

        ToolResultPart reply = ConversationTranscript.toolResult(question, answer.answerText());
        receipts.add(reply);
        state.setPendingToolBatch(null);
        ToolBatchOrigin origin = new ToolBatchOrigin(pending.originRunId(), pending.originAssistantMessageSequence());
        if (pending.originRunId() != null) {
            run.persistence().appendTool(runState, origin, reply, 0);
            runState.advanceSequence();
        } else if (!remaining.isEmpty()) {
            // 老快照没有可关联的公开助手消息，只为尚未执行的调用补写一条。
            int sequence = runState.nextSequence();
            run.persistence().appendAssistant(runState, AssistantMessage.builder().toolCalls(remaining).build());
            runState.clearPartialText();
            runState.advanceSequence();
            origin = new ToolBatchOrigin(runState.runId(), sequence);
        }
        return executeRemaining(origin, options, allowed, receipts, answer.receivedAt());
    }

    private WorkflowHandoff executeRemaining(ToolBatchOrigin origin, ToolCallingChatOptions options, List<String> allowed,
            List<ToolResultPart> receipts, String receivedAt) {
        RunState runState = run.state();
        List<ToolCall> calls = state.lastAssistant().getToolCalls();
        Map<String, Object> values = new LinkedHashMap<>(options.getToolContext());
        values.put(AgentTool.RUN_ID, runState.runId());
        values.put(AgentTool.MODEL_ITERATION, state.getAgentIteration());
        values.put(AgentTool.ASSISTANT_MESSAGE_SEQUENCE, origin.originAssistantMessageSequence());
        ToolContext invocation = new ToolContext(values);
        WorkflowHandoff handoff = null;
        for (ToolCall call : calls.subList(receipts.size(), calls.size())) {
            long started = System.nanoTime();
            run.events().toolStarted(runState.modelIteration(), call);
            ToolExecutionResult result = invoke(call, invocation);
            if (result instanceof AwaitUserInputResult waiting) {
                state.setPendingToolBatch(new PendingToolBatch(waiting.pendingQuestion(), receipts, allowed,
                        origin.originRunId(), origin.originAssistantMessageSequence()));
                return null;
            }
            if (result instanceof WorkflowHandoffResult workflow) {
                List<ToolCall> tail = calls.subList(receipts.size(), calls.size());
                List<ToolResultPart> uncommitted = handoffReceipts(tail);
                handoff = new WorkflowHandoff(workflow, origin.originAssistantMessageSequence(), tail,
                        uncommitted.stream().map(receipt -> run.persistence().located(runState.runId(), receipt, origin)).toList());
                receipts.addAll(uncommitted);
                break;
            }

            ToolResultPart receipt = ((ToolReceiptResult) result).receipt();
            long duration = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            run.persistence().appendTool(runState, origin, receipt, duration);
            runState.advanceSequence();
            run.events().toolCommitted(runState.modelIteration(), call, receipt, duration);
            receipts.add(receipt);
        }
        state.insertToolResponse(ToolResponseMessage.builder().results(receipts)
                .metadata(receivedAt == null ? Map.of() : Map.of("receivedAt", receivedAt)).build());
        return handoff;
    }

    private boolean deniedWorkflowWrite(ToolCall call) {
        return run.state().inWorkflow() && MemoryTool.isWrite(call.name());
    }

    private ToolExecutionResult invoke(ToolCall call, ToolContext invocation) {
        // 工作流不提供写工具。模型强行发起写调用时只生成拒绝回执，不进入工具执行器。
        if (deniedWorkflowWrite(call)) {
            return new ToolReceiptResult(new ToolResultPart(call.id(), call.name(),
                    List.of(TextPart.of("Error: 工作流只能查询长期记忆")), true, null, Map.of()));
        }
        return executor.invoke(state, tools.get(call.name()), call, invocation);
    }

    private List<ToolResultPart> handoffReceipts(List<ToolCall> calls) {
        List<ToolResultPart> receipts = new ArrayList<>();
        receipts.add(ConversationTranscript.toolResult(calls.get(0), "工作流已启动"));
        for (ToolCall call : calls.subList(1, calls.size())) {
            receipts.add(ConversationTranscript.toolResult(call, "工作流已接管，本次未执行")
                    .withAttributes(Map.of(ConversationTranscript.TOOL_SKIPPED, "true")));
        }
        return receipts;
    }
}
