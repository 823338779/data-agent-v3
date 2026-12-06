package com.metricplatform.runtimeimpl.workflow;

import java.util.List;
import java.util.Map;

/** 公开给聊天界面的待答问题，完整子 Agent 状态只保存在服务端。 */
public record PendingQuestion(String interruptionId, String toolCallId, String question, List<String> options,
        List<Review> reviews) {
    public record Review(String toolCallId, String toolName, String arguments, List<String> allowedDecisions) {
        public static Review from(Map<?, ?> item) {
            List<?> allowed = (List<?>) item.get("allowedDecisions");
            return new Review((String) item.get("toolCallId"), (String) item.get("toolName"),
                    (String) item.get("arguments"), allowed.stream().map(String.class::cast).toList());
        }
    }

    public PendingQuestion(String interruptionId, String toolCallId, String question, List<String> options) {
        this(interruptionId, toolCallId, question, options, List.of());
    }

    public static PendingQuestion fromWorkflow(Object workflow) {
        if (!(workflow instanceof Map<?, ?> graph) || !(graph.get("pendingQuestion") instanceof Map<?, ?> pending)) {
            return null;
        }
        List<?> choices = (List<?>) pending.get("options");
        return new PendingQuestion((String) pending.get("interruptionId"), (String) pending.get("toolCallId"),
                (String) pending.get("question"), choices == null ? List.of() : choices.stream().map(String.class::cast).toList(),
                pending.get("reviews") instanceof List<?> reviews
                        ? reviews.stream().map(item -> Review.from((Map<?, ?>) item)).toList() : List.of());
    }

    public boolean matches(WorkflowFeedback reply) {
        return reply != null && interruptionId.equals(reply.interruptionId()) && toolCallId.equals(reply.toolCallId());
    }
}
