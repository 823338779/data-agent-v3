package com.dataagent.runtime.workflow;

import com.dataagent.model.workflow.PendingQuestion;
import com.dataagent.model.workflow.WorkflowFeedback;
import java.time.Instant;
import com.dataagent.tool.workflow.AskUserTool;

import com.dataagent.runtime.hook.Hook;
import com.dataagent.model.workflow.PendingQuestion.Review;
import com.dataagent.model.workflow.WorkflowFeedback.Decision;
import com.dataagent.model.workflow.WorkflowFeedback.Result;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.part.MessagePart;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolCallPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.tool.ToolCallback;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 在工具分发前冻结整个批次。所有人工决定校验通过后才派发获准执行的调用。 */
public final class HumanInTheLoopHook implements Hook {
    private static final JsonMapper JSON = JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private static final List<Result> APPROVAL = List.of(Result.APPROVED, Result.EDITED, Result.REJECTED);
    private final Map<String, List<Result>> approvalOn;

    public HumanInTheLoopHook() { this(Map.of()); }

    public HumanInTheLoopHook(Map<String, List<Result>> approvalOn) {
        Map<String, List<Result>> rules = new HashMap<>();
        approvalOn.forEach((tool, allowed) -> {
            if (allowed.isEmpty()) throw new IllegalArgumentException("工具审批至少需要一种决定");
            rules.put(tool, List.copyOf(allowed));
        });
        rules.put(AskUserTool.NAME, List.of(Result.RESPONDED));
        this.approvalOn = Map.copyOf(rules);
    }

    @Override
    public String getName() { return "human_in_the_loop"; }

    public List<Result> allowedDecisions(ToolCallback tool) {
        return approvalOn.getOrDefault(tool.getToolDefinition().name(),
                tool.getToolMetadata().requiresConfirmation() ? APPROVAL : List.of());
    }

    public interface BatchExecutor {
        List<ToolResultPart> execute(List<ToolCall> calls, Set<ToolCall> approved);
    }

    public Map<String, Object> interrupt(String node, String thread, int iteration, List<Message> messages,
            List<ToolCallback> tools, List<String> actions) {
        AssistantMessage assistant = (AssistantMessage) messages.get(messages.size() - 1);
        List<ToolCall> calls = assistant.getToolCalls();
        List<Map<String, Object>> reviews = new ArrayList<>();
        Map<String, Object> primary = null;
        for (int position = 0; position < calls.size(); position++) {
            ToolCall call = calls.get(position);
            ToolCallback tool = tools.stream().filter(t -> t.getToolDefinition().name().equals(call.name())).findFirst().orElse(null);
            if (tool == null) continue;
            List<Result> allowed = allowedDecisions(tool);
            if (allowed.isEmpty()) continue;
            Map<String, Object> item = new LinkedHashMap<>(Map.of("toolCallId", call.id(), "toolName", call.name(),
                    "position", position, "allowedDecisions", allowed.stream().map(Enum::name).toList()));
            item.put("arguments", call.arguments());
            reviews.add(item);
            if (primary == null || call.name().equals(AskUserTool.NAME)) primary = item;
        }
        if (reviews.isEmpty()) return Map.of();
        if (calls.stream().filter(call -> AskUserTool.NAME.equals(call.name())).count() > 1) {
            throw new IllegalArgumentException("每个批次只能有一个待答问题");
        }
        if (calls.stream().anyMatch(call -> tools.stream().noneMatch(t -> t.getToolDefinition().name().equals(call.name())))) {
            throw new IllegalArgumentException("审批批次包含未提供的工具");
        }
        String question = "请审核工具调用：" + String.join("、", reviews.stream().map(r -> (String) r.get("toolName")).toList());
        List<String> options = new ArrayList<>();
        if (AskUserTool.NAME.equals(primary.get("toolName"))) {
            JsonNode args = JSON.readTree((String) primary.get("arguments"));
            question = args.path("question").asString("").trim();
            if (question.isEmpty()) throw new IllegalArgumentException("提问不能为空");
            args.path("options").forEach(option -> options.add(option.asString()));
            actions.stream().filter(action -> !options.contains(action)).forEach(options::add);
        }
        String id = UUID.randomUUID().toString();
        Map<String, Object> pending = Map.of("interruptionId", id, "toolCallId", primary.get("toolCallId"),
                "question", question, "options", options, "reviews", reviews);
        Map<String, Object> interruption = new LinkedHashMap<>(pending);
        interruption.putAll(primary);
        Map<String, String> ref = Map.of("childThreadId", thread, "childCheckpointId", UUID.randomUUID().toString());
        Map<String, Object> child = new LinkedHashMap<>(ref);
        child.put("agentName", node);
        child.put("cursor", "settleToolBatch");
        child.put("iteration", iteration);
        child.put("batchProgress", 0);
        child.put("messages", List.copyOf(messages));
        child.put("interruption", interruption);
        return Map.of("childRef", ref, "child", child, "pendingQuestion", pending,
                "answer", assistant.getText().isBlank() ? question : assistant.getText() + "\n" + question);
    }

    private static List<Review> checkedReviews(String node, Map<?, ?> state) {
        Map<?, ?> owner = (Map<?, ?>) state.get("child");
        Map<?, ?> ref = (Map<?, ?>) state.get("childRef");
        Map<?, ?> interruption = (Map<?, ?>) owner.get("interruption");
        PendingQuestion pending = PendingQuestion.fromWorkflow(state);
        if (!node.equals(owner.get("agentName")) || !"settleToolBatch".equals(owner.get("cursor"))
                || !owner.get("childThreadId").equals(ref.get("childThreadId"))
                || !owner.get("childCheckpointId").equals(ref.get("childCheckpointId"))
                || !pending.interruptionId().equals(interruption.get("interruptionId"))
                || !pending.toolCallId().equals(interruption.get("toolCallId"))) throw invalidCheckpoint();
        List<?> messages = (List<?>) owner.get("messages");
        List<ToolCall> calls = ((AssistantMessage) messages.get(messages.size() - 1)).getToolCalls();
        List<?> items = interruption.get("reviews") instanceof List<?> current ? current : List.of(interruption);
        List<Review> reviews = new ArrayList<>();
        for (Object item : items) {
            Map<?, ?> fields = (Map<?, ?>) item;
            Review review = Review.from(fields);
            ToolCall original = calls.get(((Number) fields.get("position")).intValue());
            if (!original.id().equals(review.toolCallId()) || !original.name().equals(review.toolName())
                    || !Objects.equals(original.arguments(), review.arguments())) throw invalidCheckpoint();
            reviews.add(review);
        }
        Review primary = Review.from(interruption);
        if (!reviews.contains(primary) || (pending.reviews().isEmpty()
                ? !(reviews.size() == 1 && primary.toolName().equals(AskUserTool.NAME) && primary.allowedDecisions().equals(List.of("RESPONDED")))
                : !reviews.equals(pending.reviews()))) throw invalidCheckpoint();
        return reviews;
    }

    public static void verifyCheckpoint(Map<?, ?> state) {
        checkedReviews((String) state.get("nextNode"), state);
    }

    private static IllegalStateException invalidCheckpoint() { return new IllegalStateException("反馈与原工具批次不匹配"); }

    public List<Message> resume(String node, Map<String, Object> state, List<ToolCallback> available, BatchExecutor executor) {
        List<Review> reviews = checkedReviews(node, state);
        PendingQuestion pending = PendingQuestion.fromWorkflow(state);
        if (!pending.interruptionId().equals(state.get("interruptionId")) || !pending.toolCallId().equals(state.get("toolCallId"))) {
            throw invalidCheckpoint();
        }
        Map<?, ?> owner = (Map<?, ?>) state.get("child");
        List<?> saved = (List<?>) owner.get("messages");
        List<Decision> decisions = state.get("reviewDecisions") instanceof List<?> items
                ? items.stream().map(value -> value instanceof Decision decision ? decision : JSON.convertValue(value, Decision.class)).toList()
                : textAnswer(reviews, (String) state.get("userReply"));
        return settleBatch(saved.stream().map(Message.class::cast).toList(), reviews, decisions, state.get("receivedAt"), available, executor);
    }

    public List<Message> resumeChatBatch(List<Message> messages, PendingQuestion pending, WorkflowFeedback feedback,
            String answer, Instant receivedAt, List<ToolCallback> available, BatchExecutor executor) {
        if (!pending.matches(feedback)) throw new StaleWorkflowFeedbackException();
        pending.verifyAgainst((AssistantMessage) messages.get(messages.size() - 1));
        List<Decision> decisions = feedback.decisions() == null ? textAnswer(pending.reviews(), answer) : feedback.decisions();
        return settleBatch(messages, pending.reviews(), decisions, receivedAt.toString(), available, executor);
    }

    private List<Message> settleBatch(List<Message> history, List<Review> reviews, List<Decision> decisions,
            Object receivedAt, List<ToolCallback> available, BatchExecutor executor) {
        Map<String, Decision> byId = new HashMap<>();
        for (Decision decision : decisions) {
            Review review = reviews.stream().filter(r -> r.toolCallId().equals(decision.toolCallId())).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("未知的审批调用"));
            if (!review.toolName().equals(decision.toolName()) || decision.result() == null
                    || !review.allowedDecisions().contains(decision.result().name()) || byId.put(decision.toolCallId(), decision) != null) {
                throw new IllegalArgumentException("无效或重复的审批决定");
            }
            if (decision.result() == Result.EDITED && (decision.arguments() == null || !JSON.readTree(decision.arguments()).isObject())) {
                throw new IllegalArgumentException("修改后的工具参数必须是 JSON 对象");
            }
            if (decision.result() == Result.RESPONDED && (decision.response() == null || decision.response().isBlank())) {
                throw new IllegalArgumentException("人工回答不能为空");
            }
        }
        if (byId.size() != reviews.size()) throw new IllegalArgumentException("请提交整个批次的审批决定");

        List<Message> messages = new ArrayList<>(history);
        AssistantMessage batch = (AssistantMessage) messages.remove(messages.size() - 1);
        List<MessagePart> parts = new ArrayList<>();
        List<ToolCall> dispatch = new ArrayList<>();
        List<ToolCall> approved = new ArrayList<>();
        Map<String, ToolResultPart> results = new HashMap<>();
        for (MessagePart part : batch.getParts()) {
            if (part instanceof ToolCallPart original) {
                ToolCall call = original.toolCall();
                Decision decision = byId.get(call.id());
                if (decision != null && (decision.result() == Result.RESPONDED || decision.result() == Result.REJECTED)) {
                    boolean rejected = decision.result() == Result.REJECTED;
                    String response = decision.response();
                    results.put(call.id(), new ToolResultPart(call.id(), call.name(),
                            List.of(TextPart.of(rejected ? "用户拒绝执行" + (response == null ? "" : "：" + response) : response)),
                            rejected, null, Map.of()));
                } else {
                    if (decision != null && decision.result() == Result.EDITED) {
                        call = new ToolCall(call.id(), call.type(), call.name(), decision.arguments());
                        part = new ToolCallPart(call, original.payload(), original.attributes());
                    }
                    String name = call.name();
                    ToolCallback tool = available.stream().filter(t -> t.getToolDefinition().name().equals(name)).findFirst()
                            .orElseThrow(() -> new IllegalStateException("待执行工具已不可用：" + name));
                    if (decision == null && !allowedDecisions(tool).isEmpty()) throw new IllegalStateException("工具需要新的审批：" + name);
                    if (decision != null) approved.add(call);
                    dispatch.add(call);
                }
            }
            parts.add(part);
        }
        messages.add(AssistantMessage.builder().parts(parts).properties(batch.getMetadata()).build());
        if (!dispatch.isEmpty()) executor.execute(List.copyOf(dispatch), Set.copyOf(approved)).forEach(r -> results.put(r.id(), r));
        List<ToolResultPart> ordered = batch.getToolCalls().stream().map(call -> results.get(call.id())).toList();
        ToolResponseMessage.Builder reply = ToolResponseMessage.builder().results(ordered);
        if (receivedAt != null) reply.metadata(Map.of("receivedAt", receivedAt));
        messages.add(reply.build());
        return messages;
    }

    private static List<Decision> textAnswer(List<Review> reviews, String answer) {
        if (reviews.size() != 1 || !reviews.get(0).toolName().equals(AskUserTool.NAME)) {
            throw new IllegalArgumentException("工具审批需要结构化决定");
        }
        return List.of(new Decision(reviews.get(0).toolCallId(), AskUserTool.NAME, Result.RESPONDED, null, answer));
    }
}
