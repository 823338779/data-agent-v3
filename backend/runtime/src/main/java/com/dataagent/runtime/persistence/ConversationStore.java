package com.dataagent.runtime.persistence;

import com.dataagent.model.plan.ExecutionPlan;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AgentState;
import com.dataagent.model.persistence.ConversationRunStatus;
import com.dataagent.model.workflow.WorkflowSnapshot;
import java.util.List;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.part.ToolResultPart;

/** 已受理 Run 的消息、工作流进度和终态写入。会话受理与查询由应用层负责。 */
public interface ConversationStore {
    /** 创建 RUNNING 态工作流实例并绑定到当前 Run。 */
    WorkflowSnapshot startWorkflow(AccountIdentity identity, String sessionId, String runId, WorkflowSnapshot initial);

    /** 在同一 Run 内推进工作流到下一个节点快照并返回更新后的绑定版本。 */
    WorkflowSnapshot advanceWorkflow(AccountIdentity identity, String runId, WorkflowSnapshot current, WorkflowSnapshot next);

    /** 将工作流提交为 WAITING 态（仅更新工作流实例，不结束 Run）。 */
    void pauseWorkflow(AccountIdentity identity, String runId, WorkflowSnapshot current, WorkflowSnapshot next);

    /** 将工作流提交为 COMPLETED 态（仅更新工作流实例，不结束 Run）。 */
    void completeWorkflow(AccountIdentity identity, String runId, WorkflowSnapshot current, WorkflowSnapshot next);

    /** 恢复工作流时工具范围不满足，归还待答并标记本次 Run 失败。 */
    void rejectWorkflowResume(AccountIdentity identity, String runId, WorkflowSnapshot current, String note, ExecutionPlan progress);

    /** 按运行内序号保存模型发出工具请求时的完整助手消息。 */
    void appendAssistant(AccountIdentity identity, String runId, int messageSequence, int modelIteration, AssistantMessage message);

    /** 独立提交单个工具回执，关联发起调用的助手消息，并记录耗时（毫秒）。 */
    void appendToolResult(AccountIdentity identity, String runId, int messageSequence, int modelIteration, int assistantMessageSequence,
            ToolResultPart result, long durationMs, ExecutionPlan progress);

    /** 一并提交最终回答、完整状态和成功终态；state 中已包含最终回答。 */
    void finishCompleted(AccountIdentity identity, String runId, int messageSequence, int modelIteration,
            AgentState state, AssistantMessage answer, ExecutionPlan progress);

    /** 保存未完成运行的终态和已输出的部分正文。 */
    void finishIncomplete(AccountIdentity identity, String runId, ConversationRunStatus status, String note,
            int messageSequence, int modelIteration, AssistantMessage partialMessage, ExecutionPlan progress);
}
