package com.dataagent.model.persistence;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;
import com.dataagent.model.chat.PendingQuestion;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 在一次一致性读取中取得的会话摘要和运行历史。 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ConversationSnapshot {
    /** 当前会话的标识、标题和最近活动时间。 */
    @JsonProperty("sessionSummary")
    private ConversationSummary conversationSummary;
    /** 该会话的所有运行，包含读取时仍在进行的运行。 */
    private List<ConversationRun> runs;
    private PendingQuestion pendingQuestion;
}
