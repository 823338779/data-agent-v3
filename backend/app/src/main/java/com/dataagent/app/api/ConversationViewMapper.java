package com.dataagent.app.api;

import java.util.HashMap;
import java.util.Map;

import com.dataagent.model.agent.AgentToolCall;
import com.dataagent.persistence.service.HistoryMessages;
import com.dataagent.runtime.helper.ConversationTranscript;
import com.dataagent.model.persistence.ConversationRun;
import com.dataagent.model.persistence.ConversationRunStatus;
import com.dataagent.model.persistence.ConversationSnapshot;
import com.dataagent.model.persistence.ConversationSummary;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** 在 HTTP 出口把 Spring AI 消息投影为聊天界面的 JSON，按一次提问合并多次模型输出。 */
final class ConversationViewMapper {
    /** 与 SSE 共用 AgentToolCall 的公开 JSON 字段。 */
    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();

    private ConversationViewMapper() {}

    static ObjectNode from(ConversationSnapshot snapshot) {
        ConversationSummary session = snapshot.getConversationSummary();
        ObjectNode view = JSON_MAPPER.createObjectNode().put("id", session.getSessionId()).put("title", session.getTitle());
        ArrayNode messages = view.putArray("messages");
        if (snapshot.getPendingQuestion() != null) view.set("pendingQuestion", JSON_MAPPER.valueToTree(snapshot.getPendingQuestion()));
        // 先建立全会话回执索引，因为恢复后的回执可能写在另一个 Run。
        Map<String, Map<Integer, Map<String, ToolResponseMessage>>> receiptsByOriginRunId = indexReceipts(snapshot);
        ConversationRun pendingQuestionRun = snapshot.getRuns().stream()
                .filter(run -> run.getRunStatus() == ConversationRunStatus.COMPLETED)
                .reduce((previous, latest) -> latest).orElse(null);
        if (snapshot.getPendingQuestion() != null) {
            pendingQuestionRun = snapshot.getRuns().stream().filter(run -> run.getMessages().stream()
                    .filter(AssistantMessage.class::isInstance).map(AssistantMessage.class::cast)
                    .flatMap(message -> message.getToolCalls().stream())
                    .anyMatch(call -> call.id().equals(snapshot.getPendingQuestion().toolCallId())))
                    .reduce((previous, latest) -> latest).orElse(pendingQuestionRun);
        }
        for (ConversationRun run : snapshot.getRuns()) {
            ArrayNode parts = JSON_MAPPER.createArrayNode();
            boolean containsPendingQuestionCall = snapshot.getPendingQuestion() != null && run.getMessages().stream()
                    .filter(AssistantMessage.class::isInstance).map(AssistantMessage.class::cast)
                    .flatMap(message -> message.getToolCalls().stream())
                    .anyMatch(call -> call.id().equals(snapshot.getPendingQuestion().toolCallId()));
            Map<Integer, Map<String, ToolResponseMessage>> receiptsByAssistantSequence = receiptsByOriginRunId.getOrDefault(run.getRunId(), Map.of());
            boolean hasPendingToolCall = false;
            for (Message message : run.getMessages()) {
                if (message instanceof UserMessage user) {
                    messages.addObject().put("id", run.getRunId() + ":user").put("role", "user")
                            .put("content", user.getText()).putNull("parts").putNull("state")
                            .putNull("phase").putNull("note");
                } else if (message instanceof AssistantMessage assistant) {
                    // 兼容升级前以正文保存的工作流待答问题，回复时再补齐原位置的落库调用。
                    if (run == pendingQuestionRun && !containsPendingQuestionCall && snapshot.getPendingQuestion() != null
                            && assistant.getText().equals(snapshot.getPendingQuestion().questionText()) && !assistant.hasToolCalls()) {
                        assistant = AssistantMessage.builder()
                                .toolCalls(ConversationTranscript.workflowQuestion(snapshot.getPendingQuestion()).getToolCalls())
                                .properties(assistant.getMetadata()).build();
                    }
                    int modelIteration = (int) assistant.getMetadata().get(HistoryMessages.MODEL_ITERATION);
                    if (!assistant.getText().isEmpty()) {
                        parts.addObject().put("kind", "text").put("iteration", modelIteration)
                                .put("text", assistant.getText()).putNull("tool").putNull("state");
                    }
                    Map<String, ToolResponseMessage> receiptsByToolCallId = receiptsByAssistantSequence.getOrDefault(
                            assistant.getMetadata().get(HistoryMessages.MESSAGE_SEQUENCE), Map.of());
                    for (AssistantMessage.ToolCall call : assistant.getToolCalls()) {
                        ToolResponseMessage receipt = receiptsByToolCallId.get(call.id());
                        boolean awaitingAnswer = run == pendingQuestionRun && snapshot.getPendingQuestion() != null
                                && snapshot.getPendingQuestion().toolCallId().equals(call.id()) && receipt == null;
                        String toolDisplayState = awaitingAnswer ? "pending" : toolState(run.getRunStatus(), receipt);
                        hasPendingToolCall |= "pending".equals(toolDisplayState);
                        AgentToolCall tool = new AgentToolCall(call.id(), call.name(), call.arguments(),
                                receipt == null ? null : receipt.getResults().get(0).toToolResponse().responseData(),
                                "error".equals(toolDisplayState), receipt == null ? null :
                                        ((Number) receipt.getMetadata().get(HistoryMessages.TOOL_DURATION_MS)).longValue());
                        parts.addObject().put("kind", "tool").put("iteration", modelIteration)
                                .putNull("text").put("state", toolDisplayState).set("tool", JSON_MAPPER.valueToTree(tool));
                    }
                }
            }
            String responseState = switch (run.getRunStatus()) {
                case RUNNING -> "streaming";
                case COMPLETED -> "completed";
                case FAILED -> "failed";
                case CANCELLED, INTERRUPTED -> "stopped";
                case ITERATION_LIMIT -> "limit";
            };
            messages.addObject().put("id", run.getRunId() + ":assistant").put("role", "assistant")
                    .putNull("content").put("state", responseState).put("phase", hasPendingToolCall ? "tool" : "model")
                    .put("note", run.getStatusNote()).set("parts", parts);
        }
        return view;
    }

    private static Map<String, Map<Integer, Map<String, ToolResponseMessage>>> indexReceipts(ConversationSnapshot snapshot) {
        Map<String, Map<Integer, Map<String, ToolResponseMessage>>> index = new HashMap<>();
        for (ConversationRun run : snapshot.getRuns()) {
            for (Message message : run.getMessages()) {
                if (!(message instanceof ToolResponseMessage receipt)) continue;
                org.springframework.ai.chat.messages.part.ToolResultPart part = receipt.getResults().get(0);
                // 跨 Run 回执按发起调用的 Run 配对；普通回执使用它实际写入的 Run。
                String originRunId = part.attributes().getOrDefault(ConversationTranscript.TOOL_ORIGIN_RUN, run.getRunId());
                int assistantMessageSequence = ((Number) receipt.getMetadata().get(HistoryMessages.ASSISTANT_MESSAGE_SEQUENCE)).intValue();
                index.computeIfAbsent(originRunId, ignored -> new HashMap<>()).computeIfAbsent(assistantMessageSequence, ignored -> new HashMap<>())
                        .put(part.id(), receipt);
            }
        }
        return index;
    }

    /** 活动运行仍可能提交回执，结束后缺少回执表示结果未确认。 */
    private static String toolState(ConversationRunStatus runStatus, ToolResponseMessage receipt) {
        if (receipt == null) return runStatus == ConversationRunStatus.RUNNING ? "pending" : "unknown";
        // 未执行是明确状态，不能因回执没有错误旗标就显示为成功。
        if (receipt.getResults().get(0).attributes().containsKey(ConversationTranscript.TOOL_SKIPPED)) return "skipped";
        return receipt.getResults().get(0).isError() ? "error" : "success";
    }
}
