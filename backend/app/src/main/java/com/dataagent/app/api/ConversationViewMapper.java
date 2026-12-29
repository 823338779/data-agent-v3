package com.dataagent.app.api;

import com.dataagent.model.agent.AgentToolCall;
import com.dataagent.model.agent.ContextCompression;
import com.dataagent.model.agent.ContextCompressionStatus;
import com.dataagent.model.api.ConversationHistoryResponse;
import com.dataagent.model.api.ConversationMessagePartView;
import com.dataagent.model.api.ConversationMessageView;
import com.dataagent.model.persistence.ConversationRun;
import com.dataagent.model.persistence.ConversationRunStatus;
import com.dataagent.model.persistence.ConversationHistoryView;
import com.dataagent.model.persistence.ConversationHistoryEvent;
import com.dataagent.model.persistence.ConversationSummary;
import com.dataagent.model.workflow.WorkflowNodeProgress;
import com.dataagent.model.workflow.WorkflowNodeStatus;
import com.dataagent.persistence.service.HistoryMessages;
import com.dataagent.runtime.helper.ConversationTranscript;
import com.dataagent.tool.chat.AskUserTool;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.MessagePart;
import org.springframework.ai.chat.messages.part.ReasoningPart;
import org.springframework.util.StringUtils;

/** 在 HTTP 出口把 Spring AI 消息投影为聊天界面的结构化响应，按一次提问合并多次模型输出。 */
final class ConversationViewMapper {

    private ConversationViewMapper() {}

    static ConversationHistoryResponse from(ConversationHistoryView snapshot) {
        ConversationSummary session = snapshot.getConversationSummary();
        List<ConversationMessageView> messages = new ArrayList<>();
        String questionRunId = null;
        for (ConversationRun run : snapshot.getRuns()) {
            // 待答问题属于最近提交检查点的 Run，父工具可能在更早的 Run 发起。
            if (snapshot.getPendingQuestion() != null && run.getRunStatus() == ConversationRunStatus.COMPLETED) {
                questionRunId = run.getRunId();
            }
        }
        // 先建立全会话回执索引，因为跨 Run 恢复完成的工作流/提问回执会写在后续 Run 中。
        Map<String, Map<Integer, Map<String, ToolResponseMessage>>> receiptsByOriginRunId = indexReceipts(snapshot);
        // 优先使用快照中记录的父挂起工具调用 ID（如 startWorkFlow 的 callId），未显式提供时回退到 pendingQuestion.toolCallId。
        String pendingToolCallId = snapshot.getPendingToolCallId() != null
                ? snapshot.getPendingToolCallId()
                : snapshot.getPendingQuestion() == null ? null : snapshot.getPendingQuestion().toolCallId();
        // 定位发起该挂起工具调用的原始 Run ID，确保跨多轮暂停后原 Run 中的 startWorkFlow 卡片仍显示为 pending。
        String pendingToolOriginRunId = snapshot.getPendingToolOriginRunId();
        if (pendingToolOriginRunId == null && pendingToolCallId != null) {
            pendingToolOriginRunId = snapshot.getRuns().stream().filter(run -> run.getEvents().stream()
                    .map(ConversationHistoryEvent::message)
                    .filter(AssistantMessage.class::isInstance).map(AssistantMessage.class::cast)
                    .flatMap(message -> message.getToolCalls().stream())
                    .anyMatch(call -> call.id().equals(pendingToolCallId)))
                    .reduce((previous, latest) -> latest).map(ConversationRun::getRunId).orElse(null);
        }
        for (ConversationRun run : snapshot.getRuns()) {
            List<ConversationMessagePartView> parts = new ArrayList<>();
            Map<Integer, Map<String, ToolResponseMessage>> receiptsByAssistantSequence = receiptsByOriginRunId.getOrDefault(run.getRunId(), Map.of());
            boolean hasPendingToolCall = false;
            // 一个 Run 串行推进节点。开始和结束事件之间的工具请求属于该次访问，回执仍按原请求配对。
            int activeNode = -1;
            int activeCompression = -1;
            for (ConversationHistoryEvent event : run.getEvents()) {
                if (event.compression() != null) {
                    ConversationMessagePartView part = ConversationMessagePartView.compression(event.iteration(), event.compression());
                    if (event.compression().status() == ContextCompressionStatus.RUNNING) {
                        activeCompression = parts.size();
                        parts.add(part);
                    } else {
                        parts.set(activeCompression, part);
                        activeCompression = -1;
                    }
                    continue;
                }
                if (event.node() != null) {
                    if (event.node().status() == WorkflowNodeStatus.RECORDED) {
                        parts.add(ConversationMessagePartView.workflow(event.node()));
                    } else if (event.node().status() == WorkflowNodeStatus.RUNNING) {
                        activeNode = parts.size();
                        parts.add(ConversationMessagePartView.workflow(event.node()));
                    } else {
                        parts.set(activeNode, ConversationMessagePartView.workflow(event.node()));
                        activeNode = -1;
                    }
                    continue;
                }
                Message message = event.message();
                if (message instanceof UserMessage user) {
                    messages.add(ConversationMessageView.user(run.getRunId() + ":user", user.getText()));
                } else if (message instanceof AssistantMessage assistant) {
                    int modelIteration = (int) assistant.getMetadata().get(HistoryMessages.MODEL_ITERATION);
                    String reasoningText = extractReasoningText(assistant);
                    if (!reasoningText.isEmpty()) {
                        parts.add(ConversationMessagePartView.reasoning(modelIteration, reasoningText));
                    }
                    if (StringUtils.hasLength(assistant.getText())) {
                        parts.add(ConversationMessagePartView.text(modelIteration, assistant.getText()));
                    }
                    Map<String, ToolResponseMessage> receiptsByToolCallId = receiptsByAssistantSequence.getOrDefault(
                            assistant.getMetadata().get(HistoryMessages.MESSAGE_SEQUENCE), Map.of());
                    for (AssistantMessage.ToolCall call : assistant.getToolCalls()) {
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
                                        ((Number) receipt.getMetadata().get(HistoryMessages.TOOL_DURATION_MS)).longValue(),
                                activeNode < 0 ? null : parts.get(activeNode).node().visitId());
                        parts.add(ConversationMessagePartView.tool(modelIteration, tool, toolDisplayState));
                    }
                }
            }
            // 服务重启或运行中止时，没收到结果的压缩不能一直显示为执行中。
            if (activeCompression >= 0 && run.getRunStatus() != ConversationRunStatus.RUNNING) {
                ConversationMessagePartView part = parts.get(activeCompression);
                ContextCompression interrupted = part.compression().withStatus(ContextCompressionStatus.INTERRUPTED);
                parts.set(activeCompression, ConversationMessagePartView.compression(part.iteration(), interrupted));
            }
            // 失败或服务重启时没有下一次节点提交，由同一快照中的 Run 终态收尾。
            if (activeNode >= 0 && run.getRunStatus() != ConversationRunStatus.RUNNING) {
                WorkflowNodeProgress node = parts.get(activeNode).node();
                WorkflowNodeStatus status = switch (run.getRunStatus()) {
                    case INTERRUPTED, CANCELLED -> WorkflowNodeStatus.INTERRUPTED;
                    case ITERATION_LIMIT -> WorkflowNodeStatus.ITERATION_LIMIT;
                    default -> WorkflowNodeStatus.FAILED;
                };
                parts.set(activeNode, ConversationMessagePartView.workflow(node.withStatus(status, run.getStatusNote())));
            }
            String responseState = switch (run.getRunStatus()) {
                case RUNNING -> "streaming";
                case COMPLETED -> "completed";
                case FAILED -> "failed";
                case CANCELLED, INTERRUPTED -> "stopped";
                case ITERATION_LIMIT -> "limit";
            };
            messages.add(ConversationMessageView.assistant(run.getRunId() + ":assistant", parts,
                    responseState, hasPendingToolCall ? "tool" : "model", run.getStatusNote()));
        }
        return new ConversationHistoryResponse(session.getSessionId(), session.getTitle(), messages,
                snapshot.getPendingQuestion(), snapshot.getOdsBinding(), session.getGitBranch());
    }

    private static Map<String, Map<Integer, Map<String, ToolResponseMessage>>> indexReceipts(ConversationHistoryView snapshot) {
        Map<String, Map<Integer, Map<String, ToolResponseMessage>>> index = new HashMap<>();
        for (ConversationRun run : snapshot.getRuns()) {
            for (ConversationHistoryEvent event : run.getEvents()) {
                if (!(event.message() instanceof ToolResponseMessage receipt)) continue;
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
