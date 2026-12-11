package com.dataagent.runtime.persistence;

import com.dataagent.model.persistence.CheckpointState;
import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.persistence.ConversationRunStatus;
import com.dataagent.model.persistence.ConversationSnapshot;
import com.dataagent.model.persistence.ConversationSummary;
import com.dataagent.model.persistence.RunStartContext;
import com.dataagent.model.workflow.WorkflowBinding;
import com.dataagent.model.workflow.WorkflowSnapshot;

import java.util.List;
import java.util.Optional;
import com.dataagent.model.chat.QuestionReply;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.ToolResultPart;

/** 按显式账号身份保存会话与执行进度。多个账号可共用同一个实例。 */
public interface ConversationStore {
    /** 原子登记本轮提问并恢复最近成功的状态。会话已有活动运行时抛出 {@link ActiveConversationRunException}。 */
    RunStartContext begin(AccountIdentity identity, String sessionId, UserMessage question,
            QuestionReply questionReply);

    /** 直接为当前会话和 Run 绑定并持久化一个初始工作流快照。 */
    WorkflowBinding startWorkflow(AccountIdentity identity, String sessionId, String runId, WorkflowSnapshot initial);

    /** 从聊天工具批次交接启动工作流，并在同一事务内提交启动回执及被跳过的剩余工具回执。 */
    WorkflowBinding startWorkflow(AccountIdentity identity, String sessionId, String runId, WorkflowSnapshot initial,
            int messageSequence, int modelIteration, int assistantMessageSequence, List<ToolResultPart> receipts);

    /** 在同一 Run 内推进工作流到下一个节点快照并返回更新后的绑定版本。 */
    WorkflowBinding advanceWorkflow(AccountIdentity identity, String runId, WorkflowBinding current, WorkflowSnapshot next);

    /** 同时提交工作流等待或完成状态、用户可见的回复及 Run 终态。 */
    void finishWorkflow(AccountIdentity identity, String runId, WorkflowBinding current, WorkflowSnapshot next,
            CheckpointState publicState, int messageSequence, int modelIteration, AssistantMessage publicAnswer);

    /** 工作流执行失败或超轮次时，保存已消费的用户回答并写入未完成终态。 */
    void finishWorkflowIncomplete(AccountIdentity identity, String runId, WorkflowBinding current,
            ConversationRunStatus status, String note, int messageSequence, int modelIteration);

    /** 恢复工作流时工具范围不满足，归还待答并标记本次 Run 失败。 */
    void rejectWorkflowResume(AccountIdentity identity, String runId, WorkflowBinding current, String note);

    /** 按运行内序号保存模型发出工具请求时的完整助手消息。 */
    void appendAssistant(AccountIdentity identity, String runId, int messageSequence, int modelIteration, AssistantMessage message);

    /** 独立提交单个工具回执，关联发起调用的助手消息，并记录耗时（毫秒）。 */
    void appendToolResult(AccountIdentity identity, String runId, int messageSequence, int modelIteration, int assistantMessageSequence,
            ToolResultPart result, long durationMs);

    /** 一并提交最终回答、完整状态和成功终态；state 中已包含最终回答。 */
    void finishCompleted(AccountIdentity identity, String runId, int messageSequence, int modelIteration,
            CheckpointState state, AssistantMessage answer);

    /** 保存未完成运行的终态和已输出的部分正文。 */
    void finishIncomplete(AccountIdentity identity, String runId, ConversationRunStatus status, String note,
            int messageSequence, int modelIteration, AssistantMessage partialMessage);

    /** 按最近活动时间倒序返回至多 50 个会话，时间相同时按 sessionId 升序。 */
    List<ConversationSummary> recent(AccountIdentity identity);

    /** 返回指定会话的一致快照。 */
    Optional<ConversationSnapshot> snapshot(AccountIdentity identity, String sessionId);

    /** 只修改已有会话的标题，不改变会话活动时间及运行状态。 */
    void rename(AccountIdentity identity, String sessionId, String title);

    /** 删除会话。会话仍有活动运行时抛出 {@link ActiveConversationRunException}。 */
    void clear(AccountIdentity identity, String sessionId);
}
