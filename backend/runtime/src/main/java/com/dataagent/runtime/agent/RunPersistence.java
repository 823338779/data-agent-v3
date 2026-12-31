package com.dataagent.runtime.agent;

import com.dataagent.model.agent.AgentLoopState;
import com.dataagent.model.agent.ContextCompression;
import com.dataagent.model.agent.RunContext;
import com.dataagent.model.persistence.ConversationRunStatus;
import com.dataagent.model.persistence.RunMessageCursor;
import com.dataagent.model.tool.ToolBatchOrigin;
import com.dataagent.model.workflow.WorkflowPauseCommit;
import com.dataagent.runtime.helper.ConversationTranscript;
import com.dataagent.runtime.persistence.RunExecutionStore;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.part.ToolResultPart;

/** 绑定当前 Run 的上下文和进度游标，执行持久化写入；游标推进与事件推送由调用方在写入成功后处理。 */
public final class RunPersistence {
    private final RunExecutionStore store;
    private final RunContext context;
    private final RunProgress progress;

    /** 绑定本次 Run 的存储实现、不可变上下文与实时进度游标。 */
    public RunPersistence(RunExecutionStore store, RunContext context, RunProgress progress) {
        this.store = store;
        this.context = context;
        this.progress = progress;
    }

    void recordCompression(int iteration, ContextCompression compression) {
        store.recordCompressionEvent(context.identity(), context.runId(), iteration, compression);
    }

    /** 按当前游标保存模型发出工具调用时的完整助手消息，不修改序号和流式缓存。 */
    public void recordAssistantToolRequest(AssistantMessage message) {
        store.recordAssistantToolRequest(currentCursor(), message);
    }

    /** 提交一条公开工具回执；调用方负责在写入成功后推进消息序号。 */
    public void recordToolReceipt(ToolBatchOrigin origin, ToolResultPart receipt, long durationMs) {
        runUninterruptibly(() -> store.recordToolResultReceipt(currentCursor(),
                origin.assistantMessageSequence(), located(context.runId(), receipt, origin), durationMs));
    }

    /** 为跨 Run 的公开回执补写原 Run 标识，不修改模型历史中的原回执。 */
    public ToolResultPart located(String runId, ToolResultPart receipt, ToolBatchOrigin origin) {
        if (runId.equals(origin.runId())) return receipt;
        Map<String, String> attributes = new LinkedHashMap<>(receipt.attributes());
        attributes.put(ConversationTranscript.TOOL_ORIGIN_RUN, origin.runId());
        return receipt.withAttributes(attributes);
    }

    /** 普通聊天回答、ask_user 待答或工作流启动确认待答时，一并提交公开回复、聊天断点与 Run 成功终态。 */
    void completeRunWithCheckpoint(AgentLoopState chatState, AssistantMessage visibleReply) {
        store.completeRunWithCheckpoint(currentCursor(), chatState, visibleReply);
    }

    /** 工作流节点暂停待答时，同一事务内提交工作流暂停变更、公开回复、聊天断点与 Run 成功终态。 */
    void pauseWorkflowAndCompleteRunWithCheckpoint(AgentLoopState chatState, AssistantMessage visibleReply,
            WorkflowPauseCommit workflowPause) {
        store.pauseWorkflowAndCompleteRunWithCheckpoint(currentCursor(), chatState, visibleReply, workflowPause);
    }

    /** 提交失败或超轮次终态以及已有残余正文，不写新的可恢复聊天断点。 */
    void abortRunWithoutCheckpoint(ConversationRunStatus terminalStatus, String statusNote) {
        AssistantMessage partial = progress.partialAssistantMessage();
        runUninterruptibly(() -> store.abortRunWithoutCheckpoint(currentCursor(), terminalStatus, statusNote, partial));
    }

    private RunMessageCursor currentCursor() {
        return new RunMessageCursor(context.identity(), context.runId(),
                progress.nextMessageSequence(), progress.modelCallCount());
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
