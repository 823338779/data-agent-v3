package com.dataagent.runtime.agent;

import com.dataagent.model.agent.AgentLoopState;
import com.dataagent.model.agent.ContextCompression;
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

/** 绑定当前 Run 的上下文和进度游标，执行持久化写入；游标推进与事件推送由调用方在写入成功后处理。 */
public final class RunPersistence {
    private final ConversationStore store;
    private final RunContext context;
    private final RunProgress progress;

    /** 绑定本次 Run 的存储实现、不可变上下文与实时进度游标。 */
    public RunPersistence(ConversationStore store, RunContext context, RunProgress progress) {
        this.store = store;
        this.context = context;
        this.progress = progress;
    }

    void appendCompression(int iteration, ContextCompression compression) {
        store.appendCompression(context.identity(), context.runId(), iteration, compression);
    }

    /** 按当前游标保存完整助手消息，不修改序号和流式缓存。 */
    public void appendAssistant(AssistantMessage message) {
        store.appendAssistant(context.identity(), context.runId(), progress.nextMessageSequence(),
                progress.modelCallCount(), message);
    }

    /** 提交一条公开工具回执；调用方负责在写入成功后推进消息序号。 */
    public void appendTool(ToolBatchOrigin origin, ToolResultPart receipt, long durationMs) {
        runUninterruptibly(() -> store.appendToolResult(context.identity(), context.runId(), progress.nextMessageSequence(),
                progress.modelCallCount(), origin.assistantMessageSequence(),
                located(context.runId(), receipt, origin), durationMs));
    }

    /** 为跨 Run 的公开回执补写原 Run 标识，不修改模型历史中的原回执。 */
    public ToolResultPart located(String runId, ToolResultPart receipt, ToolBatchOrigin origin) {
        if (runId.equals(origin.runId())) return receipt;
        Map<String, String> attributes = new LinkedHashMap<>(receipt.attributes());
        attributes.put(ConversationTranscript.TOOL_ORIGIN_RUN, origin.runId());
        return receipt.withAttributes(attributes);
    }

    /** 普通聊天回答、待答或工作流暂停时，一并提交工作流暂停变更（若有）、公开回复、聊天快照和 Run 成功终态。 */
    void finishCompleted(AgentLoopState chatState, AssistantMessage visible, WorkflowPauseCommit workflowPause) {
        store.finishCompleted(context.identity(), context.runId(), progress.nextMessageSequence(),
                progress.modelCallCount(), chatState, visible, workflowPause);
    }

    /** 恢复工作流时因工具范围变化拒绝恢复，归还待答现场并标记本次 Run 失败。 */
    void rejectWorkflowResume(WorkflowSnapshot workflow, String note) {
        store.rejectWorkflowResume(context.identity(), context.runId(), workflow, note);
    }

    /** 提交失败或超轮次终态以及已有正文，不写新的可恢复聊天快照。 */
    void finishIncomplete(ConversationRunStatus status, String note) {
        AssistantMessage partial = progress.partialAssistantMessage();
        runUninterruptibly(() -> store.finishIncomplete(context.identity(), context.runId(), status, note,
                progress.nextMessageSequence(), progress.modelCallCount(), partial));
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
