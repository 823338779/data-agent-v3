package com.dataagent.model.workflow;

import java.util.List;
import java.util.Map;
import java.util.HashSet;
import java.util.Set;
import java.util.Objects;
import org.springframework.ai.chat.messages.AssistantMessage;

/** 公开给聊天界面的待答问题，完整子 Agent 状态只保存在服务端。 */
public record PendingQuestion(String interruptionId, String toolCallId, String question, List<String> options,
        List<Review> reviews) {
    public record Review(String toolCallId, String toolName, String arguments, List<String> allowedDecisions) {
        public Review { allowedDecisions = List.copyOf(allowedDecisions); }
        public static Review from(Map<?, ?> item) {
            List<?> allowed = (List<?>) item.get("allowedDecisions");
            return new Review((String) item.get("toolCallId"), (String) item.get("toolName"),
                    (String) item.get("arguments"), allowed.stream().map(String.class::cast).toList());
        }
    }

    public PendingQuestion(String interruptionId, String toolCallId, String question, List<String> options) {
        this(interruptionId, toolCallId, question, options, List.of());
    }

    public PendingQuestion {
        options = List.copyOf(options);
        reviews = List.copyOf(reviews);
    }

    public void verifyAgainst(AssistantMessage batch) {
        Set<String> seen = new HashSet<>();
        boolean foundQuestion = false;
        for (Review review : reviews) {
            boolean isQuestion = review.toolCallId().equals(toolCallId);
            boolean matched = batch.getToolCalls().stream().anyMatch(call -> call.id().equals(review.toolCallId())
                    && call.name().equals(review.toolName()) && Objects.equals(call.arguments(), review.arguments()));
            if (!matched || !seen.add(review.toolCallId()) || isQuestion != "ask_user".equals(review.toolName())
                    || (isQuestion ? !review.allowedDecisions().equals(List.of("RESPONDED"))
                            : review.allowedDecisions().isEmpty() || !List.of("APPROVED", "EDITED", "REJECTED").containsAll(review.allowedDecisions()))) {
                throw new IllegalStateException("待答记录与原工具批次不匹配");
            }
            foundQuestion |= isQuestion;
        }
        if (!foundQuestion) throw new IllegalStateException("缺少待答工具调用");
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
