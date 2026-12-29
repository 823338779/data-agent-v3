package com.dataagent.model.api;

import com.dataagent.model.agent.AgentToolCall;
import com.dataagent.model.agent.ContextCompression;
import com.dataagent.model.workflow.WorkflowNodeProgress;
import com.fasterxml.jackson.annotation.JsonInclude;

/** 助手消息中的单个有序分片，包含公开内容与执行进度。 */
public record ConversationMessagePartView(
        String kind,
        int iteration,
        String text,
        AgentToolCall tool,
        String state,
        @JsonInclude(JsonInclude.Include.NON_NULL) WorkflowNodeProgress node,
        @JsonInclude(JsonInclude.Include.NON_NULL) ContextCompression compression) {

    public static ConversationMessagePartView compression(int iteration, ContextCompression compression) {
        return new ConversationMessagePartView("compression", iteration, null, null, null, null, compression);
    }

    public static ConversationMessagePartView workflow(WorkflowNodeProgress node) {
        return new ConversationMessagePartView("workflow", 0, null, null, null, node, null);
    }

    public static ConversationMessagePartView reasoning(int iteration, String text) {
        return new ConversationMessagePartView("reasoning", iteration, text, null, null, null, null);
    }

    public static ConversationMessagePartView text(int iteration, String text) {
        return new ConversationMessagePartView("text", iteration, text, null, null, null, null);
    }

    public static ConversationMessagePartView tool(int iteration, AgentToolCall tool, String state) {
        return new ConversationMessagePartView("tool", iteration, null, tool, state, null, null);
    }
}
