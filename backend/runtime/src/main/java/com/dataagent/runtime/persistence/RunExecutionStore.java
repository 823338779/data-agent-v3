package com.dataagent.runtime.persistence;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AgentLoopState;
import com.dataagent.model.agent.ContextCompression;
import com.dataagent.model.persistence.ConversationRunStatus;
import com.dataagent.model.persistence.RunMessageCursor;
import com.dataagent.model.workflow.WorkflowNodeProgress;
import com.dataagent.model.workflow.WorkflowPauseCommit;
import com.dataagent.model.workflow.WorkflowSnapshot;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.part.ToolResultPart;

/** 已受理活跃 Run 的运行期事件、工作流推进与终态持久化契约。 */
public interface RunExecutionStore {

    /** 创建 RUNNING 工作流实例、绑定到当前活跃 Run，并在历史表记录节点 RUNNING 事件。 */
    void startWorkflowAndRecordRunningNode(AccountIdentity identity, String sessionId, String runId, WorkflowSnapshot snapshot);

    /** 推进工作流到下一节点快照，并在历史表依次记录上一节点完成事件与新节点 RUNNING 事件。 */
    WorkflowSnapshot advanceWorkflowAndRecordNodeEvents(AccountIdentity identity, String runId,
            WorkflowSnapshot current, WorkflowSnapshot next, WorkflowNodeProgress completedNode);

    /** 将到达 END 的工作流提交为 COMPLETED 并在历史表记录最后节点完成事件（不结束当前 Run）。 */
    void completeWorkflowAndRecordNodeEvent(AccountIdentity identity, String runId,
            WorkflowSnapshot current, WorkflowSnapshot next, WorkflowNodeProgress completedNode);

    /** 在历史表记录模型调用前的上下文压缩事件（不占用模型消息序号）。 */
    void recordCompressionEvent(AccountIdentity identity, String runId, int modelIteration, ContextCompression compression);

    /** 按当前消息序号保存模型发出工具调用时的完整助手消息。 */
    void recordAssistantToolRequest(RunMessageCursor cursor, AssistantMessage message);

    /** 按当前消息序号保存单条工具回执，关联发起该批次的助手消息序号并记录耗时。 */
    void recordToolResultReceipt(RunMessageCursor cursor, int originAssistantSequence, ToolResultPart receipt, long durationMs);

    /** 同一事务内保存公开回复、写入可恢复对话断点并将 Run 标记为 COMPLETED。 */
    void completeRunWithCheckpoint(RunMessageCursor cursor, AgentLoopState checkpoint, AssistantMessage visibleReply);

    /** 同一事务内将工作流切换为 WAITING 并记录节点等待事件、保存公开回复与对话断点，并将 Run 标记为 COMPLETED。 */
    void pauseWorkflowAndCompleteRunWithCheckpoint(RunMessageCursor cursor, AgentLoopState checkpoint,
            AssistantMessage visibleReply, WorkflowPauseCommit workflowPause);

    /** 在不写入新对话断点的前提下，保存已输出的残余回复（若有）、终止当前 Run 持有的 RUNNING 工作流并将 Run 标记为未完成终态。 */
    void abortRunWithoutCheckpoint(RunMessageCursor cursor, ConversationRunStatus terminalStatus,
            String statusNote, AssistantMessage partialReply);
}
