package com.dataagent.model.workflow;

import java.util.List;
import java.util.Map;
import org.springframework.ai.chat.messages.AssistantMessage;

/** 公开给聊天界面的待答问题，完整子 Agent 状态只保存在服务端。 */
public record PendingQuestion(String interruptionId, String toolCallId, String question, List<String> options,
        boolean workflowInvitation) {
    public static final String START_OPTION = "启动";
    private static final List<String> START_OPTIONS = List.of(START_OPTION, "不启动");

    public PendingQuestion(String interruptionId, String toolCallId, String question, List<String> options) {
        this(interruptionId, toolCallId, question, options, false);
    }

    public PendingQuestion {
        options = workflowInvitation ? START_OPTIONS : List.copyOf(options);
    }

    public void verifyAgainst(AssistantMessage batch) {
        List<AssistantMessage.ToolCall> asks = batch.getToolCalls().stream().filter(call -> "ask_user".equals(call.name())).toList();
        if (asks.size() != 1 || !toolCallId.equals(asks.get(0).id())) {
            throw new IllegalStateException("待答问题与原工具调用不匹配");
        }
    }

    public static PendingQuestion fromWorkflow(Object workflow) {
        if (!(workflow instanceof Map<?, ?> graph) || !(graph.get("pendingQuestion") instanceof Map<?, ?> pending)) return null;
        List<?> choices = (List<?>) pending.get("options");
        return new PendingQuestion((String) pending.get("interruptionId"), (String) pending.get("toolCallId"),
                (String) pending.get("question"), choices == null ? List.of() : choices.stream().map(String.class::cast).toList(),
                graph.get("startWorkflow") instanceof String);
    }

    public boolean matches(WorkflowFeedback reply) {
        return reply != null && interruptionId.equals(reply.interruptionId()) && toolCallId.equals(reply.toolCallId());
    }
}
