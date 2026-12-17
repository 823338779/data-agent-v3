package com.dataagent.model.api;

import com.dataagent.model.agent.AgentToolCall;

/** 助手消息中的单个有序分片：思考过程、正文或工具调用卡片。 */
public record ConversationMessagePartView(
        String kind,
        int iteration,
        String text,
        AgentToolCall tool,
        String state) {

    public static ConversationMessagePartView reasoning(int iteration, String text) {
        return new ConversationMessagePartView("reasoning", iteration, text, null, null);
    }

    public static ConversationMessagePartView text(int iteration, String text) {
        return new ConversationMessagePartView("text", iteration, text, null, null);
    }

    public static ConversationMessagePartView tool(int iteration, AgentToolCall tool, String state) {
        return new ConversationMessagePartView("tool", iteration, null, tool, state);
    }
}
