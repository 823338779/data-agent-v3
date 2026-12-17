package com.dataagent.model.api;

import com.dataagent.model.chat.PendingQuestion;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

/** 会话历史详情响应，按时间顺序返回消息列表及待答问题。 */
public record ConversationHistoryResponse(
        String id,
        String title,
        List<ConversationMessageView> messages,
        @JsonInclude(JsonInclude.Include.NON_NULL) PendingQuestion pendingQuestion) {
}
