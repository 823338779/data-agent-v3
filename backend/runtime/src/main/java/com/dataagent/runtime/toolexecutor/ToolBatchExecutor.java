package com.dataagent.runtime.toolexecutor;

import com.dataagent.model.plan.ExecutionPlan;
import com.dataagent.model.tool.UpdatePlanResult;
import com.dataagent.runtime.plan.PlanState;
import com.dataagent.runtime.plan.PlanRules;
import com.dataagent.tool.plan.WriteTodosTool;
import com.dataagent.tool.plan.DelegateAgentTool;
import com.dataagent.tool.workflow.StartWorkflowTool;
import com.dataagent.tool.chat.AskUserTool;

import com.dataagent.model.agent.AgentState;
import com.dataagent.model.chat.PendingToolBatch;
import com.dataagent.model.chat.UserAnswer;
import com.dataagent.model.exception.StaleQuestionReplyException;
import com.dataagent.model.exception.ToolScopeChangedException;
import com.dataagent.model.tool.AgentTool;
import com.dataagent.model.tool.AwaitUserInputResult;
import com.dataagent.model.tool.StartWorkflowResult;
import com.dataagent.model.tool.ToolBatchOrigin;
import com.dataagent.model.tool.ToolExecutionResult;
import com.dataagent.model.tool.ToolReceiptResult;
import com.dataagent.model.workflow.WorkflowExecutionResult;
import com.dataagent.runtime.agent.RunExecution;
import com.dataagent.runtime.agent.RunState;
import com.dataagent.runtime.helper.ConversationTranscript;
import com.dataagent.runtime.workflow.WorkflowRunner;
import com.dataagent.tool.memory.MemoryTool;
import tools.jackson.databind.json.JsonMapper;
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

/** 按原调用顺序提交回执。提问与工作流暂停挂起当前批次，工具执行完后交回模型继续 ReAct。 */
@RequiredArgsConstructor
public final class ToolBatchExecutor {
    private static final JsonMapper ARGUMENTS = JsonMapper.builder().build();
    private final RunExecution runExecution;
    private final AgentState state;
    private final Map<String, AgentTool> tools;
    private final ToolExecutor executor;
    private final WorkflowRunner workflows;

    public void execute(AssistantMessage reply, ToolCallingChatOptions options) {
        // 提取本轮模型实际被允许调用的工具名列表，供后续暂停恢复时校验工具范围。
        List<String> allowed = options.getToolCallbacks().stream().map(tool -> tool.getToolDefinition().name()).toList();
        // 在写入公开助手消息和执行第一个工具之前，先校验整批工具调用的合法性与 ID 唯一性。
        Set<String> ids = new HashSet<>();
        for (ToolCall call : reply.getToolCalls()) {
            Assert.hasText(call.id(), "工具调用 ID 不能为空");
            Assert.isTrue("function".equals(call.type()), "仅支持 function 类型的工具调用");
            Assert.isTrue(ids.add(call.id()), "同一批工具调用的 ID 不能重复");
            Assert.isTrue(allowed.contains(call.name()) || deniedWorkflowWrite(call),
                    () -> "工具批次包含未提供的工具：" + call.name());
        }
        RunState runState = runExecution.state();
        // 记录这条包含工具调用的助手消息在当前 Run 内的序号，作为后续所有工具回执的关联锚点。
        int sequence = runState.nextSequence();
        // 先将助手的工具调用请求写入公开历史表。
        runExecution.persistence().appendAssistant(runState, reply);
        // 清空本轮流式正文缓存并推进公开消息序号。
        runState.clearPartialText();
        runState.advanceSequence();
        // 主 Agent 发起工具调用时推送本轮完整引导正文；工作流子节点屏蔽该事件。
        if (!runState.inWorkflow()) runExecution.events().modelCompleted(runState.modelIteration(), reply.getText());
        // 构造本批次的来源锚点（originRunId + originAssistantMessageSequence）。
        ToolBatchOrigin origin = new ToolBatchOrigin(runState.runId(), sequence);
        if (reply.getToolCalls().size() > 1 && reply.getToolCalls().stream().anyMatch(this::requiresOwnTurn)) {
            List<ToolResultPart> rejected = new ArrayList<>();
            for (ToolCall call : reply.getToolCalls()) {
                ToolResultPart error = invalid(call, "本批未执行。计划更新、提问、委派、工作流需各自单独调用");
                runExecution.persistence().appendTool(runState, origin, error, 0);
                runState.advanceSequence();
                runExecution.events().toolCommitted(runState.modelIteration(), call, error, 0L);
                rejected.add(error);
            }
            state.insertToolResponse(ToolResponseMessage.builder().results(rejected).build());
            return;
        }
        // 从第 0 个调用开始顺序执行整批工具。
        executeRemaining(origin, options, allowed, new ArrayList<>(), null);
    }

    public void resume(ToolCallingChatOptions options, UserAnswer answer) {
        RunState runState = runExecution.state();
        // 取出上一轮暂停时保存在状态里的批次断点。
        PendingToolBatch pending = state.getPendingToolBatch();
        // 校验用户的回答（按钮/选项/文本）是否匹配当前挂起的待答问题。
        if (!pending.pendingQuestion().accepts(answer.questionReply(), answer.answerText())) {
            throw new StaleQuestionReplyException();
        }
        // 取出最初发起该工具批次的助手消息，并校验已完成前缀和当前暂停点（ask_user 或 startWorkFlow）与原批次一致。
        AssistantMessage request = state.lastAssistant();
        pending.verifyAgainst(request);
        List<ToolCall> calls = request.getToolCalls();
        // 复制暂停前已经执行并落库的工具回执，恢复时直接跳过不再重跑。
        List<ToolResultPart> receipts = new ArrayList<>(pending.completedReceipts());
        // 定位当前暂停点对应的工具调用（ask_user 或 startWorkFlow）。
        ToolCall pausedCall = calls.get(receipts.size());
        // 取出暂停点之后尚未执行的尾部工具调用列表。
        List<ToolCall> remaining = calls.subList(receipts.size() + 1, calls.size());
        List<String> allowed = pending.allowedToolNames();
        if (!remaining.isEmpty()) {
            // 若批次尾部还有待执行工具，在产生任何恢复副作用前先校验这些工具仍在当前可用范围内。
            if (allowed == null) throw new ToolScopeChangedException("待答批次缺少有效的原始工具范围");
            allowed = tools.keySet().stream().filter(allowed::contains).toList();
            for (ToolCall call : remaining) {
                if (!allowed.contains(call.name()) && !deniedWorkflowWrite(call)) {
                    throw new ToolScopeChangedException("待答批次的工具范围已变化：" + call.name());
                }
            }
        }

        // 沿用最初发起该批次的来源锚点，使跨 Run 产生的回执仍能准确关联回原 Run 的助手消息。
        ToolBatchOrigin origin = new ToolBatchOrigin(pending.originRunId(), pending.originAssistantMessageSequence());
        if (pending.isWorkflowPause()) {
            verifyWorkflowTarget(pausedCall, runState.requireClaimedWorkflow(pending.workflowInstanceId()).workflowName());
            long started = System.nanoTime();
            WorkflowExecutionResult workflowResult = workflows.resume(runExecution, pending.workflowInstanceId());
            if (workflowResult.isPaused()) {
                // 工作流在后续节点再次暂停（如 revise 后重新审阅）：保留原批次锚点与 workflowInstanceId，仅替换为最新的待答问题。
                state.setPendingToolBatch(pending.withWorkflowQuestion(workflowResult.pendingQuestion()));
                return;
            }
            // 工作流已到达 END 并提交 COMPLETED：将工作流最终产出封装为原 startWorkFlow 调用的真实工具回执。
            ToolResultPart receipt = ConversationTranscript.toolResult(pausedCall, workflowResult.result());
            long duration = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            // 清除批次挂起态，恢复主 Agent 正常 ReAct 流转。
            state.setPendingToolBatch(null);
            // 将跨 Run 工具回执写入公开历史（自动携带 runtime.toolOriginRun 指向原 Run）并推进消息序号。
            runExecution.persistence().appendTool(runState, origin, receipt, duration);
            runState.advanceSequence();
            // 向前端推送 startWorkFlow 的 TOOL_COMPLETED 事件。
            runExecution.events().toolCommitted(runState.modelIteration(), pausedCall, receipt, duration);
            // 加入本批次已收集回执列表，继续执行批次尾部的其余工具并插入整批 ToolResponseMessage。
            receipts.add(receipt);
            executeRemaining(origin, options, allowed, receipts, answer.receivedAt());
        } else {
            // 暂停点是普通 ask_user：直接把用户回答文本作为 ask_user 的工具回执落库并继续执行尾部工具。
            ToolResultPart reply = ConversationTranscript.toolResult(pausedCall, answer.answerText());
            receipts.add(reply);
            state.setPendingToolBatch(null);
            runExecution.persistence().appendTool(runState, origin, reply, 0);
            runState.advanceSequence();
            executeRemaining(origin, options, allowed, receipts, answer.receivedAt());
        }
    }

    private void executeRemaining(ToolBatchOrigin origin, ToolCallingChatOptions options, List<String> allowed,
            List<ToolResultPart> receipts, String receivedAt) {
        RunState runState = runExecution.state();
        List<ToolCall> calls = state.lastAssistant().getToolCalls();
        // 为本批次工具组装运行上下文（包含当前 Run ID、迭代轮次和原助手消息序号）。
        Map<String, Object> values = new LinkedHashMap<>(options.getToolContext());
        values.put(AgentTool.RUN_ID, runState.runId());
        values.put(AgentTool.MODEL_ITERATION, state.getAgentIteration());
        values.put(AgentTool.ASSISTANT_MESSAGE_SEQUENCE, origin.originAssistantMessageSequence());
        ToolContext invocation = new ToolContext(values);
        // 从已完成前缀之后开始，按原顺序逐个执行剩余工具调用。
        for (ToolCall call : calls.subList(receipts.size(), calls.size())) {
            if (runState.odsStopped() && !WriteTodosTool.NAME.equals(call.name())) {
                ToolResultPart skipped = new ToolResultPart(call.id(), call.name(),
                        List.of(TextPart.of("ODS 来源不可用，本批后续操作已跳过")), true, null,
                        Map.of(ConversationTranscript.TOOL_SKIPPED, "true"));
                runExecution.persistence().appendTool(runState, origin, skipped, 0);
                runState.advanceSequence();
                runExecution.events().toolCommitted(runState.modelIteration(), call, skipped, 0L);
                receipts.add(skipped);
                continue;
            }
            long started = System.nanoTime();
            // 子 Agent 会推进全局轮次，同一次调用的开始和完成事件仍属于发起轮次。
            int callIteration = runState.modelIteration();
            runExecution.events().toolStarted(callIteration, call);
            // 调用工具执行器（含 Hook、拦截器与参数校验，非法参数会被包装为错误 ToolReceiptResult）。
            ToolExecutionResult result = invoke(call, invocation);
            if (result instanceof AwaitUserInputResult waiting) {
                // 普通 ask_user 暂停：保存已完成前缀和待答问题到 PendingToolBatch，不写 ToolResponseMessage，直接挂起退出。
                state.setPendingToolBatch(new PendingToolBatch(waiting.pendingQuestion(), receipts, allowed,
                        origin.originRunId(), origin.originAssistantMessageSequence()));
                return;
            }
            if (result instanceof StartWorkflowResult start) {
                // 命中有参校验通过的 startWorkFlow：交由 WorkflowRunner 启动并同步推进工作流。
                WorkflowExecutionResult workflowResult = workflows.start(runExecution, start);
                if (workflowResult.isPaused()) {
                    // 工作流中途暂停：在 PendingToolBatch 中记录 workflowInstanceId 与工作流当前待答问题，挂起当前批次并退出（不写假回执）。
                    state.setPendingToolBatch(new PendingToolBatch(workflowResult.pendingQuestion(), receipts, allowed,
                            origin.originRunId(), origin.originAssistantMessageSequence(), workflowResult.workflowInstanceId()));
                    return;
                }
                // 工作流一次运行即到达 END：将最终产出作为 startWorkFlow 的真实工具回执落库、发事件，并继续执行后续工具。
                ToolResultPart receipt = ConversationTranscript.toolResult(call, workflowResult.result());
                long duration = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
                runExecution.persistence().appendTool(runState, origin, receipt, duration);
                runState.advanceSequence();
                runExecution.events().toolCommitted(callIteration, call, receipt, duration);
                receipts.add(receipt);
                continue;
            }

            ExecutionPlan progress = null;
            ToolResultPart receipt;
            if (result instanceof UpdatePlanResult update) {
                try {
                    progress = PlanRules.update(PlanState.current(state), update.change(), runState.runId());
                    String ack = "{\"planId\":\"" + progress.planId() + "\",\"version\":" + progress.version() + "}";
                    receipt = ConversationTranscript.toolResult(call, ack);
                } catch (IllegalArgumentException rejected) {
                    receipt = invalid(call, rejected.getMessage());
                }
            } else {
                receipt = ((ToolReceiptResult) result).receipt();
            }
            long duration = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            runExecution.persistence().appendTool(runState, origin, receipt, duration, progress);
            runState.advanceSequence();
            if (progress != null) {
                PlanState.put(state, progress);
                PlanState.clearFeedback(state);
                runExecution.events().planUpdated(runState.modelIteration(), progress);
            }
            runExecution.events().toolCommitted(callIteration, call, receipt, duration);
            receipts.add(receipt);
            if (lostOdsSource(runState, call, receipt)) {
                state.getBusinessData().put("odsStopCode", receipt.attributes().get("odsError"));
                runState.stopForOds();
            }
        }
        // 整批所有工具均已拿到回执：将完整 ToolResponseMessage 插入状态，驱动 ReactAgent 进入下一轮模型调用汇总。
        state.insertToolResponse(ToolResponseMessage.builder().results(receipts)
                .metadata(receivedAt == null ? Map.of() : Map.of("receivedAt", receivedAt)).build());
    }

    private boolean lostOdsSource(RunState run, ToolCall call, ToolResultPart receipt) {
        if (!run.inWorkflow() || !"dbt-modeling".equals(run.workflow().workflowName()) || !receipt.isError()
                || !Set.of("ods_list_tables", "ods_describe_table", "ods_query_sql").contains(call.name())) return false;
        String code = receipt.attributes().get("odsError");
        return "ODS_SOURCE_REQUIRED".equals(code) || "ODS_SOURCE_INVALID".equals(code);
    }

    private void verifyWorkflowTarget(ToolCall call, String graph) {
        tools.jackson.databind.JsonNode input = ARGUMENTS.readTree(call.arguments());
        boolean matches = DelegateAgentTool.NAME.equals(call.name())
                ? DelegateAgentTool.WORKFLOW.equals(graph) && DelegateAgentTool.AGENT.equals(input.path("agent").asString(""))
                : !DelegateAgentTool.WORKFLOW.equals(graph) && graph.equals(input.path("workflow").asString(""));
        if (!matches || !tools.containsKey(call.name())) {
            throw new ToolScopeChangedException("原调用与当前工作流或委派目标不匹配");
        }
    }

    private boolean requiresOwnTurn(ToolCall call) {
        if (WriteTodosTool.NAME.equals(call.name())) return true;
        return state == runExecution.state().chatState() && PlanState.current(state) != null
                && Set.of(AskUserTool.NAME, DelegateAgentTool.NAME, StartWorkflowTool.NAME).contains(call.name());
    }

    private static ToolResultPart invalid(ToolCall call, String reason) {
        return new ToolResultPart(call.id(), call.name(), List.of(TextPart.of(reason)), true, null, Map.of());
    }

    private boolean deniedWorkflowWrite(ToolCall call) {
        return runExecution.state().inWorkflow() && MemoryTool.isWrite(call.name());
    }

    private ToolExecutionResult invoke(ToolCall call, ToolContext invocation) {
        // 工作流不提供写工具。模型强行发起写调用时只生成拒绝回执，不进入工具执行器。
        if (deniedWorkflowWrite(call)) {
            return new ToolReceiptResult(new ToolResultPart(call.id(), call.name(),
                    List.of(TextPart.of("Error: 工作流只能查询长期记忆")), true, null, Map.of()));
        }
        return executor.invoke(state, tools.get(call.name()), call, invocation);
    }
}
