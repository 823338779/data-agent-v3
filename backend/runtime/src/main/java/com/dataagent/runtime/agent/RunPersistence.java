package com.dataagent.runtime.agent;

import com.dataagent.model.agent.AgentState;
import com.dataagent.runtime.plan.PlanRules;
import com.dataagent.runtime.plan.PlanState;

import com.dataagent.model.plan.ExecutionPlan;

import com.dataagent.model.persistence.ConversationRunStatus;
import com.dataagent.model.tool.ToolBatchOrigin;
import com.dataagent.runtime.helper.ConversationTranscript;
import com.dataagent.runtime.persistence.ConversationStore;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.part.ToolResultPart;

/** 从 Run 状态读取写入参数；状态更新和事件推送由调用方在写入成功后处理。 */
public final class RunPersistence {
    private final ConversationStore store;

    /** 使用受理时提供的存储实现。 */
    public RunPersistence(ConversationStore store) {
        this.store = store;
    }

    /** 按当前游标保存完整助手消息，不修改序号和流式缓存。 */
    public void appendAssistant(RunState state, AssistantMessage message) {
        store.appendAssistant(state.identity(), state.runId(), state.nextSequence(), state.modelIteration(), message);
    }

    /** 提交一条公开工具回执；调用方负责在写入成功后推进消息序号。 */
    public void appendTool(RunState state, ToolBatchOrigin origin, ToolResultPart receipt, long durationMs) {
        appendTool(state, origin, receipt, durationMs, null);
    }

    public void appendTool(RunState state, ToolBatchOrigin origin, ToolResultPart receipt, long durationMs, ExecutionPlan progress) {
        runUninterruptibly(() -> {
            store.appendToolResult(state.identity(), state.runId(), state.nextSequence(), state.modelIteration(),
                    origin.originAssistantMessageSequence(), located(state.runId(), receipt, origin), durationMs, progress);
            return null;
        });
    }

    /** 为跨 Run 的公开回执补写原 Run 标识，不修改模型历史中的原回执。 */
    public ToolResultPart located(String runId, ToolResultPart receipt, ToolBatchOrigin origin) {
        if (runId.equals(origin.originRunId())) return receipt;
        Map<String, String> attributes = new LinkedHashMap<>(receipt.attributes());
        attributes.put(ConversationTranscript.TOOL_ORIGIN_RUN, origin.originRunId());
        return receipt.withAttributes(attributes);
    }

    /** 普通聊天回答或待答时，一并提交公开回复、聊天快照和 Run 成功终态。 */
    ExecutionPlan finishCompleted(RunState state, AssistantMessage visible) {
        AgentState checkpoint = state.chatState();
        ExecutionPlan plan = PlanState.current(checkpoint);
        ExecutionPlan progress = null;
        if (plan != null) {
            checkpoint = ConversationTranscript.copyChatState(checkpoint);
            if (checkpoint.getPendingToolBatch() != null) {
                progress = PlanRules.pause(plan, state.runId());
                PlanState.put(checkpoint, progress);
            } else {
                progress = PlanRules.finish(plan);
                PlanState.clear(checkpoint);
            }
        }
        store.finishCompleted(state.identity(), state.runId(), state.nextSequence(), state.modelIteration(), checkpoint, visible, progress);
        return progress;
    }

    /** 恢复工作流时因工具范围变化拒绝恢复，归还待答现场并标记本次 Run 失败。 */
    ExecutionPlan rejectWorkflowResume(RunState state, com.dataagent.model.workflow.WorkflowSnapshot workflow, String note) {
        ExecutionPlan plan = PlanState.current(state.chatState());
        ExecutionPlan progress = plan == null ? null : PlanRules.pause(plan, workflow.answer().questionReply().waitingRunId());
        store.rejectWorkflowResume(state.identity(), state.runId(), workflow, note, progress);
        return progress;
    }

    /** 提交失败或超轮次终态以及已有正文，不写新的可恢复聊天快照。 */
    ExecutionPlan finishIncomplete(RunState state, ConversationRunStatus status, String note) {
        ExecutionPlan plan = state.chatState() == null ? null : PlanState.current(state.chatState());
        ExecutionPlan progress = plan == null ? null : PlanRules.stop(plan);
        AssistantMessage partial = state.partialAssistantMessage();
        return runUninterruptibly(() -> {
            store.finishIncomplete(state.identity(), state.runId(), status, note, state.nextSequence(),
                    state.modelIteration(), partial, progress);
            return progress;
        });
    }

    /** 临时清除进入写入时已有的线程中断标记，成功或失败退出时都恢复该标记。 */
    private static <T> T runUninterruptibly(Supplier<T> action) {
        boolean interrupted = Thread.interrupted();
        try {
            return action.get();
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }
}
