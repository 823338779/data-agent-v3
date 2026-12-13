package com.dataagent.runtime.toolexecutor;

import com.dataagent.model.agent.AgentRunContext;
import com.dataagent.model.chat.PendingToolBatch;
import com.dataagent.model.chat.UserAnswer;
import com.dataagent.model.exception.StaleQuestionReplyException;
import com.dataagent.model.exception.ToolScopeChangedException;
import com.dataagent.model.memory.MemoryChange;
import com.dataagent.model.memory.MemoryItem;
import com.dataagent.model.memory.MemoryUpsertArguments;
import com.dataagent.model.tool.AwaitUserInputResult;
import com.dataagent.model.tool.ToolBatchOrigin;
import com.dataagent.model.tool.ToolExecutionResult;
import com.dataagent.model.tool.ToolReceiptResult;
import com.dataagent.model.tool.WorkflowHandoffResult;
import com.dataagent.model.workflow.WorkflowHandoff;
import com.dataagent.runtime.agent.RunExecution;
import com.dataagent.runtime.helper.ConversationTranscript;
import com.dataagent.tool.memory.MemoryDeleteTool;
import com.dataagent.tool.memory.MemoryTool;
import com.dataagent.tool.memory.MemoryUpsertTool;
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
import org.springframework.ai.tool.ToolCallback;
import org.springframework.util.Assert;

/** 按原调用顺序提交回执。提问暂停，工作流接管，其他工具执行完再交回模型。 */
@RequiredArgsConstructor
public final class ToolBatchExecutor {
    private static final String LEGACY_MEMORY_DECISION = "memory.legacyDecision";

    private final RunExecution run;
    private final AgentRunContext context;
    private final ToolExecutor executor;

    public WorkflowHandoff execute(AssistantMessage request, ToolCallingChatOptions options) {
        List<String> allowed = options.getToolCallbacks().stream().map(tool -> tool.getToolDefinition().name()).toList();
        // 必须在写入助手消息和执行第一个工具之前校验整批。
        Set<String> ids = new HashSet<>();
        for (ToolCall call : request.getToolCalls()) {
            Assert.hasText(call.id(), "工具调用 ID 不能为空");
            Assert.isTrue("function".equals(call.type()), "仅支持 function 类型的工具调用");
            Assert.isTrue(ids.add(call.id()), "同一批工具调用的 ID 不能重复");
            Assert.isTrue(allowed.contains(call.name()) || deniedWorkflowWrite(call),
                    () -> "工具批次包含未提供的工具：" + call.name());
        }
        ToolBatchOrigin origin = new ToolBatchOrigin(context.runId(), run.saveToolRequest(request));
        return executeRemaining(origin, options, allowed, new ArrayList<>(), null);
    }

    public WorkflowHandoff resume(ToolCallingChatOptions options) {
        UserAnswer answer = context.answer();
        PendingToolBatch pending = context.state().getPendingToolBatch();
        if (!pending.pendingQuestion().accepts(answer.questionReply(), answer.answerText())) {
            throw new StaleQuestionReplyException();
        }
        AssistantMessage request = context.state().lastAssistant();
        pending.verifyAgainst(request);
        List<ToolCall> calls = request.getToolCalls();
        List<ToolResultPart> receipts = new ArrayList<>(pending.completedReceipts());
        ToolCall question = calls.get(receipts.size());
        List<ToolCall> remaining = calls.subList(receipts.size() + 1, calls.size());
        List<String> allowed = pending.allowedToolNames();
        // 只有升级前已向用户展示的记忆确认卡片携带变更快照。
        boolean legacyMemory = pending.memoryChange() != null;
        if (legacyMemory || !remaining.isEmpty()) {
            if (allowed == null) throw new ToolScopeChangedException("待答批次缺少有效的原始工具范围");
            allowed = context.tools().keySet().stream().filter(allowed::contains).toList();
            for (ToolCall call : legacyMemory ? calls.subList(receipts.size(), calls.size()) : remaining) {
                if (!allowed.contains(call.name()) && !deniedWorkflowWrite(call)) {
                    throw new ToolScopeChangedException("待答批次的工具范围已变化：" + call.name());
                }
            }
        }

        ToolResultPart reply;
        if (legacyMemory) {
            if (run.inWorkflow()) throw new ToolScopeChangedException("工作流只能查询长期记忆");
            verifyMemoryChange(question, pending.memoryChange());
            ToolResultPart decision = run.resolveMemory(pending, answer);
            // 同批还可能有普通提问，后续恢复也要识别旧版确认后的未执行写操作。
            Map<String, String> attributes = new LinkedHashMap<>(decision.attributes());
            attributes.put(LEGACY_MEMORY_DECISION, "true");
            reply = decision.withAttributes(attributes);
        } else {
            reply = ConversationTranscript.toolResult(question, answer.answerText());
        }
        receipts.add(reply);
        context.state().setPendingToolBatch(null);
        ToolBatchOrigin origin = new ToolBatchOrigin(pending.originRunId(), pending.originAssistantMessageSequence());
        if (!legacyMemory && pending.originRunId() != null) {
            run.appendTool(origin, reply, 0);
        } else if (!legacyMemory && !remaining.isEmpty()) {
            // 老快照没有可关联的公开助手消息，只为尚未执行的调用补写一条。
            int sequence = run.appendAssistant(AssistantMessage.builder().toolCalls(remaining).build());
            origin = new ToolBatchOrigin(context.runId(), sequence);
        }
        return executeRemaining(origin, options, allowed, receipts, answer.receivedAt());
    }

    private void verifyMemoryChange(ToolCall question, MemoryChange change) {
        boolean matches;
        ToolCallback tool = context.tools().get(question.name());
        if (tool instanceof MemoryDeleteTool delete) {
            matches = change.after() == null && change.before().item().id().equals(delete.parse(question.arguments()).id());
        } else if (tool instanceof MemoryUpsertTool upsert) {
            MemoryUpsertArguments input = upsert.parse(question.arguments());
            MemoryItem after = change.after();
            boolean sameTarget = "create".equals(change.operation())
                    ? change.before() == null && input.id() == null
                    : change.before().item().id().equals(input.id()) && after.id().equals(input.id());
            matches = sameTarget && after.content().equals(input.content()) && after.tags().equals(input.tags());
        } else {
            throw new ToolScopeChangedException("待答批次的记忆工具已变化");
        }
        if (!matches) throw new IllegalStateException("记忆变更与原始申请不一致");
    }

    private WorkflowHandoff executeRemaining(ToolBatchOrigin origin, ToolCallingChatOptions options, List<String> allowed,
            List<ToolResultPart> receipts, String receivedAt) {
        List<ToolCall> calls = context.state().lastAssistant().getToolCalls();
        Map<String, Object> values = new LinkedHashMap<>(options.getToolContext());
        values.put(AgentRunContext.RUN_ID, context.runId());
        values.put(AgentRunContext.MODEL_ITERATION, context.state().getAgentIteration());
        values.put(AgentRunContext.ASSISTANT_MESSAGE_SEQUENCE, origin.originAssistantMessageSequence());
        ToolContext invocation = new ToolContext(values);
        boolean legacyMemory = receipts.stream().anyMatch(receipt -> receipt.attributes().containsKey(LEGACY_MEMORY_DECISION));
        WorkflowHandoff handoff = null;
        for (ToolCall call : calls.subList(receipts.size(), calls.size())) {
            long started = System.nanoTime();
            run.toolStarted(call);
            ToolExecutionResult result = invoke(call, invocation, legacyMemory);
            if (result instanceof AwaitUserInputResult waiting) {
                context.state().setPendingToolBatch(new PendingToolBatch(waiting.pendingQuestion(), receipts, allowed,
                        origin.originRunId(), origin.originAssistantMessageSequence()));
                return null;
            }
            if (result instanceof WorkflowHandoffResult workflow) {
                List<ToolCall> tail = calls.subList(receipts.size(), calls.size());
                List<ToolResultPart> uncommitted = handoffReceipts(tail);
                handoff = new WorkflowHandoff(workflow, origin.originAssistantMessageSequence(), tail,
                        uncommitted.stream().map(receipt -> run.located(receipt, origin)).toList());
                receipts.addAll(uncommitted);
                break;
            }

            ToolResultPart receipt = ((ToolReceiptResult) result).receipt();
            long duration = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            run.appendTool(origin, receipt, duration);
            run.toolCommitted(call, receipt, duration);
            receipts.add(receipt);
        }
        context.state().insertToolResponse(ToolResponseMessage.builder().results(receipts)
                .metadata(receivedAt == null ? Map.of() : Map.of("receivedAt", receivedAt)).build());
        return handoff;
    }

    private boolean deniedWorkflowWrite(ToolCall call) {
        return run.inWorkflow() && MemoryTool.isWrite(call.name());
    }

    private ToolExecutionResult invoke(ToolCall call, ToolContext invocation, boolean legacyMemory) {
        // 工作流不提供写工具。模型强行发起写调用时只生成拒绝回执，不进入工具执行器。
        if (deniedWorkflowWrite(call)) {
            return new ToolReceiptResult(new ToolResultPart(call.id(), call.name(),
                    List.of(TextPart.of("Error: 工作流只能查询长期记忆")), true, null, Map.of()));
        }
        // 旧批次的后续写操作原本会逐条暂停，升级时不能把尚未展示的调用直接执行。
        if (legacyMemory && MemoryTool.isWrite(call.name())) {
            return new ToolReceiptResult(ConversationTranscript.toolResult(call, "旧批次中的后续记忆变更未执行，请重新询问用户")
                    .withAttributes(Map.of(ConversationTranscript.TOOL_SKIPPED, "true")));
        }
        return executor.invoke(context, call, invocation);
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
