package com.metricplatform.runtimeimpl.workflow;

import java.util.List;
import java.util.Map;

/** 公开给聊天界面的待答问题，完整子 Agent 状态只保存在服务端。 */
public record PendingQuestion(String interruptionId, String toolCallId, String question, List<String> options) {
    public static PendingQuestion fromWorkflow(Object workflow) {
        if (!(workflow instanceof Map<?, ?> graph) || !(graph.get("pendingQuestion") instanceof Map<?, ?> pending)) {
            return null;
        }
        List<?> choices = (List<?>) pending.get("options");
        return new PendingQuestion((String) pending.get("interruptionId"), (String) pending.get("toolCallId"),
                (String) pending.get("question"), choices == null ? List.of() : choices.stream().map(String.class::cast).toList());
    }

    public boolean matches(WorkflowFeedback reply) {
        return reply != null && interruptionId.equals(reply.interruptionId()) && toolCallId.equals(reply.toolCallId());
    }
}
