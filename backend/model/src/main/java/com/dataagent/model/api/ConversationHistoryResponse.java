package com.dataagent.model.api;

import com.dataagent.model.chat.PendingQuestion;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;
import com.dataagent.model.ods.OdsBinding;
import com.dataagent.model.git.GitRepositoryBranch;

/** 会话历史详情响应，按时间顺序返回消息列表及待答问题。 */
public record ConversationHistoryResponse(
        String id,
        String title,
        List<ConversationMessageView> messages,
        @JsonInclude(JsonInclude.Include.NON_NULL) PendingQuestion pendingQuestion,
        @JsonInclude(JsonInclude.Include.NON_NULL) OdsBinding odsBinding,
        @JsonInclude(JsonInclude.Include.NON_NULL) GitRepositoryBranch gitBranch) {
    public ConversationHistoryResponse(String id, String title, List<ConversationMessageView> messages,
            PendingQuestion pendingQuestion) {
        this(id, title, messages, pendingQuestion, null, null);
    }
}
