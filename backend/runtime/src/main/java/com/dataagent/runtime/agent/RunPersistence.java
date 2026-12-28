package com.dataagent.runtime.agent;

import com.dataagent.model.agent.AgentState;
import com.dataagent.model.agent.RunContext;
import com.dataagent.model.persistence.ConversationRunStatus;
import com.dataagent.model.tool.ToolBatchOrigin;
import com.dataagent.model.workflow.WorkflowPauseCommit;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.runtime.helper.ConversationTranscript;
import com.dataagent.runtime.persistence.ConversationStore;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.part.ToolResultPart;

/** 从 Run 上下文和游标读取写入参数；状态更新和事件推送由调用方在写入成功后处理。 */
public final class RunPersistence {
    private final ConversationStore store;

    /** 使用受理时提供的存储实现。 */
    public RunPersistence(ConversationStore store) {
        this.store = store;
    }

    /** 按当前游标保存完整助手消息，不修改序号和流式缓存。 */
    public void appendAssistant(RunContext context, RunState state, AssistantMessage message) {
        store.appendAssistant(context.identity(), context.runId(), state.nextSequence(), state.modelIteration(), message);
    }

    /** 提交一条公开工具回执；调用方负责在写入成功后推进消息序号。 */
    public void appendTool(RunContext context, RunState state, ToolBatchOrigin origin, ToolResultPart receipt, long durationMs) {
        runUninterruptibly(() -> store.appendToolResult(context.identity(), context.runId(), state.nextSequence(),
                state.modelIteration(), origin.originAssistantMessageSequence(),
                located(context.runId(), receipt, origin), durationMs));
    }

    /** 为跨 Run 的公开回执补写原 Run 标识，不修改模型历史中的原回执。 */
    public ToolResultPart located(String runId, ToolResultPart receipt, ToolBatchOrigin origin) {
        if (runId.equals(origin.originRunId())) return receipt;
        Map<String, String> attributes = new LinkedHashMap<>(receipt.attributes());
        attributes.put(ConversationTranscript.TOOL_ORIGIN_RUN, origin.originRunId());
        return receipt.withAttributes(attributes);
    }

    /** 普通聊天回答、待答或工作流暂停时，一并提交工作流暂停变更（若有）、公开回复、聊天快照和 Run 成功终态。 */
    void finishCompleted(RunContext context, RunState state, AgentState chatState,
            AssistantMessage visible, WorkflowPauseCommit workflowPause) {
        store.finishCompleted(context.identity(), context.runId(), state.nextSequence(), state.modelIteration(),
                chatState, visible, workflowPause);
    }

    /** 恢复工作流时因工具范围变化拒绝恢复，归还待答现场并标记本次 Run 失败。 */
    void rejectWorkflowResume(RunContext context, WorkflowSnapshot workflow, String note) {
        store.rejectWorkflowResume(context.identity(), context.runId(), workflow, note);
    }

    /** 提交失败或超轮次终态以及已有正文，不写新的可恢复聊天快照。 */
    void finishIncomplete(RunContext context, RunState state, ConversationRunStatus status, String note) {
        AssistantMessage partial = state.partialAssistantMessage();
        runUninterruptibly(() -> store.finishIncomplete(context.identity(), context.runId(), status, note,
                state.nextSequence(), state.modelIteration(), partial));
    }

    /** 临时清除进入写入时已有的线程中断标记，成功或失败退出时都恢复该标记。 */
    private static void runUninterruptibly(Runnable action) {
        boolean interrupted = Thread.interrupted();
        try {
            action.run();
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }
}
