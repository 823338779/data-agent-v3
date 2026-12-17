package com.dataagent.model.api;

import com.dataagent.model.plan.ExecutionPlan;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

/** 会话历史中的单条消息视图（用户提问或一次运行的完整助手回复）。 */
public record ConversationMessageView(
        String id,
        String role,
        String content,
        List<ConversationMessagePartView> parts,
        String state,
        String phase,
        String note,
        @JsonInclude(JsonInclude.Include.NON_NULL) ExecutionPlan plan) {

    public static ConversationMessageView user(String id, String content) {
        return new ConversationMessageView(id, "user", content, null, null, null, null, null);
    }

    public static ConversationMessageView assistant(String id, List<ConversationMessagePartView> parts,
            String state, String phase, String note, ExecutionPlan plan) {
        return new ConversationMessageView(id, "assistant", null, parts, state, phase, note, plan);
    }
}
