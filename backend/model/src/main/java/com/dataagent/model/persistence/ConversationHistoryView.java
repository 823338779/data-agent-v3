package com.dataagent.model.persistence;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;
import com.dataagent.model.ods.OdsBinding;
import com.dataagent.model.git.GitRepositoryBranch;
import com.dataagent.model.chat.PendingQuestion;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 在一次一致性读取中取得的会话摘要和运行历史。 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ConversationHistoryView {
    /** 当前会话的标识、标题和最近活动时间。 */
    @JsonProperty("sessionSummary")
    private ConversationSummary conversationSummary;
    /** 该会话的所有运行，包含读取时仍在进行的运行。 */
    private List<ConversationRun> runs;
    private PendingQuestion pendingQuestion;
    /** 当前暂停中的父工具调用 ID（ask_user 或 startWorkFlow 的调用 ID）。 */
    private String pendingToolCallId;
    /** 发起当前暂停工具调用的 Run ID。 */
    private String pendingToolOriginRunId;
    private OdsBinding odsBinding;
    private GitRepositoryBranch gitBranch;

    public ConversationHistoryView(ConversationSummary conversationSummary, List<ConversationRun> runs,
            PendingQuestion pendingQuestion, String pendingToolCallId, String pendingToolOriginRunId) {
        this(conversationSummary, runs, pendingQuestion, pendingToolCallId, pendingToolOriginRunId, null, null);
    }

    public ConversationHistoryView(ConversationSummary conversationSummary, List<ConversationRun> runs,
                                   PendingQuestion pendingQuestion) {
        this(conversationSummary, runs, pendingQuestion,
                pendingQuestion == null ? null : pendingQuestion.toolCallId(), null);
    }
}
