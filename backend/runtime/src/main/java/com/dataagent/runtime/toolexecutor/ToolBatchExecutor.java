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
import java.util.UUID;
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
    private final RunExecution run;
    private final AgentRunContext context;
    private final ToolExecutor executor;

    public void execute(AssistantMessage request, ToolCallingChatOptions options) {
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
        executeRemaining(origin, options, allowed, new ArrayList<>(), null);
    }

    public void resume(ToolCallingChatOptions options) {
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
        boolean memory = pending.memoryChange() != null;
        if (memory || !remaining.isEmpty()) {
            if (allowed == null) throw new ToolScopeChangedException("待答批次缺少有效的原始工具范围");
            allowed = context.tools().keySet().stream().filter(allowed::contains).toList();
            for (ToolCall call : memory ? calls.subList(receipts.size(), calls.size()) : remaining) {
                if (!allowed.contains(call.name()) && !deniedWorkflowWrite(call)) {
                    throw new ToolScopeChangedException("待答批次的工具范围已变化：" + call.name());
                }
            }
        }

        if (memory) {
            if (run.inWorkflow()) throw new ToolScopeChangedException("工作流只能查询长期记忆");
            verifyMemoryChange(question, pending.memoryChange());
        }
        ToolResultPart reply = memory ? run.resolveMemory(pending, answer)
                : ConversationTranscript.toolResult(question, answer.answerText());
        receipts.add(reply);
        context.state().setPendingToolBatch(null);
        ToolBatchOrigin origin = new ToolBatchOrigin(pending.originRunId(), pending.originAssistantMessageSequence());
        if (!memory && pending.originRunId() != null) {
            run.appendTool(origin, reply, 0);
        } else if (!memory && !remaining.isEmpty()) {
            // 老快照没有可关联的公开助手消息，只为尚未执行的调用补写一条。
            int sequence = run.appendAssistant(AssistantMessage.builder().toolCalls(remaining).build());
            origin = new ToolBatchOrigin(context.runId(), sequence);
        }
        executeRemaining(origin, options, allowed, receipts, answer.receivedAt());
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

    private void executeRemaining(ToolBatchOrigin origin, ToolCallingChatOptions options, List<String> allowed,
            List<ToolResultPart> receipts, String receivedAt) {
        List<ToolCall> calls = context.state().lastAssistant().getToolCalls();
        Map<String, Object> values = new LinkedHashMap<>(options.getToolContext());
        values.put(AgentRunContext.RUN_ID, context.runId());
        values.put(AgentRunContext.MODEL_ITERATION, context.state().getModelIteration());
        values.put(AgentRunContext.ASSISTANT_MESSAGE_SEQUENCE, origin.originAssistantMessageSequence());
        ToolContext invocation = new ToolContext(values);
        Set<String> conflicts = new HashSet<>();
        for (ToolResultPart receipt : receipts) {
            String id = receipt.attributes().get("memory.conflictId");
            if (id != null) conflicts.add(id);
        }
        for (ToolCall call : calls.subList(receipts.size(), calls.size())) {
            long started = System.nanoTime();
            run.toolStarted(call);
            ToolExecutionResult result = invoke(call, invocation, conflicts);
            if (result instanceof AwaitUserInputResult waiting) {
                context.state().setPendingToolBatch(new PendingToolBatch(waiting.pendingQuestion(), receipts, allowed,
                        origin.originRunId(), origin.originAssistantMessageSequence(), waiting.memoryChange()));
                return;
            }
            if (result instanceof WorkflowHandoffResult workflow) {
                List<ToolCall> tail = calls.subList(receipts.size(), calls.size());
                List<ToolResultPart> uncommitted = handoffReceipts(tail);
                context.state().setWorkflowHandoff(new WorkflowHandoff(workflow, origin.originAssistantMessageSequence(), tail,
                        uncommitted.stream().map(receipt -> run.located(receipt, origin)).toList()));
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
    }

    private boolean deniedWorkflowWrite(ToolCall call) {
        return run.inWorkflow() && MemoryTool.isWrite(call.name());
    }

    private ToolExecutionResult invoke(ToolCall call, ToolContext invocation, Set<String> conflicts) {
        // 工作流不提供写工具。模型强行发起写调用时只生成拒绝回执，不进入工具执行器。
        if (deniedWorkflowWrite(call)) {
            return new ToolReceiptResult(new ToolResultPart(call.id(), call.name(),
                    List.of(TextPart.of("Error: 工作流只能查询长期记忆")), true, null, Map.of()));
        }
        if (conflictsWithPrefix(call, conflicts)) {
            return new ToolReceiptResult(ConversationTranscript.toolResult(call, "记忆已变化，请重新查询后再申请")
                    .withAttributes(Map.of(ConversationTranscript.TOOL_SKIPPED, "true")));
        }
        return executor.invoke(context, call, invocation);
    }

    private boolean conflictsWithPrefix(ToolCall call, Set<String> conflicts) {
        if (conflicts.isEmpty()) return false;
        ToolCallback tool = context.tools().get(call.name());
        try {
            if (tool instanceof MemoryDeleteTool delete) return conflicts.contains(delete.parse(call.arguments()).id().toString());
            if (!(tool instanceof MemoryUpsertTool upsert)) return false;
            UUID id = upsert.parse(call.arguments()).id();
            return id != null && conflicts.contains(id.toString());
        } catch (IllegalArgumentException invalidInput) {
            return false; // 保留工具对非法参数的错误回执。
        }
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
