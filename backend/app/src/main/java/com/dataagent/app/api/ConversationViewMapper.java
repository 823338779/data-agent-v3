package com.dataagent.app.api;

import com.dataagent.model.plan.ExecutionPlan;
import com.dataagent.tool.chat.AskUserTool;
import com.dataagent.tool.plan.WriteTodosTool;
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
import org.springframework.ai.chat.messages.part.MessagePart;
import org.springframework.ai.chat.messages.part.ReasoningPart;
import org.springframework.util.StringUtils;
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
        Map<String, ExecutionPlan> plans = new HashMap<>();
        String questionRunId = null;
        for (ConversationRun run : snapshot.getRuns()) {
            // 待答问题属于最近提交检查点的 Run，父工具可能在更早的 Run 发起。
            if (snapshot.getPendingQuestion() != null && run.getRunStatus() == ConversationRunStatus.COMPLETED) {
                questionRunId = run.getRunId();
            }
            ExecutionPlan plan = run.getPlan();
            if (plan != null) {
                plans.merge(plan.originRunId(), plan, (a, b) -> a.version() > b.version() ? a : b);
            }
        }
        if (snapshot.getPendingQuestion() != null) view.set("pendingQuestion", JSON_MAPPER.valueToTree(snapshot.getPendingQuestion()));
        // 先建立全会话回执索引，因为跨 Run 恢复完成的工作流/提问回执会写在后续 Run 中。
        Map<String, Map<Integer, Map<String, ToolResponseMessage>>> receiptsByOriginRunId = indexReceipts(snapshot);
        // 优先使用快照中记录的父挂起工具调用 ID（如 startWorkFlow 的 callId），未显式提供时回退到 pendingQuestion.toolCallId。
        String pendingToolCallId = snapshot.getPendingToolCallId() != null
                ? snapshot.getPendingToolCallId()
                : snapshot.getPendingQuestion() == null ? null : snapshot.getPendingQuestion().toolCallId();
        // 定位发起该挂起工具调用的原始 Run ID，确保跨多轮暂停后原 Run 中的 startWorkFlow 卡片仍显示为 pending。
        String pendingToolOriginRunId = snapshot.getPendingToolOriginRunId();
        if (pendingToolOriginRunId == null && pendingToolCallId != null) {
            pendingToolOriginRunId = snapshot.getRuns().stream().filter(run -> run.getMessages().stream()
                    .filter(AssistantMessage.class::isInstance).map(AssistantMessage.class::cast)
                    .flatMap(message -> message.getToolCalls().stream())
                    .anyMatch(call -> call.id().equals(pendingToolCallId)))
                    .reduce((previous, latest) -> latest).map(ConversationRun::getRunId).orElse(null);
        }
        for (ConversationRun run : snapshot.getRuns()) {
            ArrayNode parts = JSON_MAPPER.createArrayNode();
            Map<Integer, Map<String, ToolResponseMessage>> receiptsByAssistantSequence = receiptsByOriginRunId.getOrDefault(run.getRunId(), Map.of());
            boolean hasPendingToolCall = false;
            for (Message message : run.getMessages()) {
                if (message instanceof UserMessage user) {
                    messages.addObject().put("id", run.getRunId() + ":user").put("role", "user")
                            .put("content", user.getText()).putNull("parts").putNull("state")
                            .putNull("phase").putNull("note");
                } else if (message instanceof AssistantMessage assistant) {
                    int modelIteration = (int) assistant.getMetadata().get(HistoryMessages.MODEL_ITERATION);
                    String reasoningText = extractReasoningText(assistant);
                    if (!reasoningText.isEmpty()) {
                        parts.addObject().put("kind", "reasoning").put("iteration", modelIteration)
                                .put("text", reasoningText).putNull("tool").putNull("state");
                    }
                    if (StringUtils.hasLength(assistant.getText())) {
                        parts.addObject().put("kind", "text").put("iteration", modelIteration)
                                .put("text", assistant.getText()).putNull("tool").putNull("state");
                    }
                    Map<String, ToolResponseMessage> receiptsByToolCallId = receiptsByAssistantSequence.getOrDefault(
                            assistant.getMetadata().get(HistoryMessages.MESSAGE_SEQUENCE), Map.of());
                    for (AssistantMessage.ToolCall call : assistant.getToolCalls()) {
                        if (WriteTodosTool.NAME.equals(call.name())) continue;
                        ToolResponseMessage receipt = receiptsByToolCallId.get(call.id());
                        boolean pendingParent = run.getRunId().equals(pendingToolOriginRunId) && call.id().equals(pendingToolCallId);
                        boolean pendingQuestion = run.getRunId().equals(questionRunId) && AskUserTool.NAME.equals(call.name())
                                && call.id().equals(snapshot.getPendingQuestion().toolCallId());
                        boolean awaitingAnswer = receipt == null && (pendingParent || pendingQuestion);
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
            ObjectNode assistantView = messages.addObject().put("id", run.getRunId() + ":assistant").put("role", "assistant")
                    .putNull("content").put("state", responseState).put("phase", hasPendingToolCall ? "tool" : "model")
                    .put("note", run.getStatusNote()).set("parts", parts);
            ExecutionPlan plan = plans.get(run.getRunId());
            if (plan != null) assistantView.set("plan", JSON_MAPPER.valueToTree(plan));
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

    private static String extractReasoningText(AssistantMessage assistant) {
        StringBuilder reasoning = new StringBuilder();
        for (MessagePart part : assistant.getParts()) {
            if (part instanceof ReasoningPart reasoningPart) {
                String visible = StringUtils.hasLength(reasoningPart.text())
                        ? reasoningPart.text() : reasoningPart.summary();
                if (StringUtils.hasLength(visible)) {
                    reasoning.append(visible);
                }
            }
        }
        return reasoning.toString();
    }

    /** 活动运行仍可能提交回执，结束后缺少回执表示结果未确认。 */
    private static String toolState(ConversationRunStatus runStatus, ToolResponseMessage receipt) {
        if (receipt == null) return runStatus == ConversationRunStatus.RUNNING ? "pending" : "unknown";
        // 未执行是明确状态，不能因回执没有错误旗标就显示为成功。
        if (receipt.getResults().get(0).attributes().containsKey(ConversationTranscript.TOOL_SKIPPED)) return "skipped";
        return receipt.getResults().get(0).isError() ? "error" : "success";
    }
}
