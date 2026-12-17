package com.dataagent.persistence.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.part.MessagePart;
import org.springframework.ai.chat.messages.part.ReasoningPart;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolCallPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;

/** 构造持久化的助手消息和工具回执，统一历史记录的元数据键。 */
public final class HistoryMessages {
    /** 消息在一次运行中的写入序号，0 留给用户提问。 */
    public static final String MESSAGE_SEQUENCE = "messageSequence";
    /** 生成助手正文或发起工具调用的模型轮次。 */
    public static final String MODEL_ITERATION = "modelIteration";
    /** 取消或失败时保存的可见正文，只供界面展示。 */
    public static final String PARTIAL_CONTENT = "partialContent";
    /** 工具请求所在的助手消息序号，用来区分跨轮复用的调用 ID。 */
    public static final String ASSISTANT_MESSAGE_SEQUENCE = "assistantMessageSequence";
    /** 这条工具回执对应的执行耗时，单位为毫秒。 */
    public static final String TOOL_DURATION_MS = "toolDurationMs";

    private HistoryMessages() {}

    /** 从已保存的公开正文和工具请求恢复助手消息，运行位置随消息元数据返回。 */
    public static AssistantMessage restoreAssistant(int messageSequence, int modelIteration, String text,
            List<AssistantMessage.ToolCall> calls, boolean partial) {
        return restoreAssistant(messageSequence, modelIteration, List.of(), text, calls, partial);
    }

    /** 从已保存的公开思考过程、正文和工具请求恢复助手消息，不保留供应商内部载荷或属性。 */
    public static AssistantMessage restoreAssistant(int messageSequence, int modelIteration, List<String> reasoningTexts,
            String text, List<AssistantMessage.ToolCall> calls, boolean partial) {
        List<MessagePart> parts = new ArrayList<>();
        for (String reasoning : reasoningTexts) {
            if (!reasoning.isEmpty()) {
                parts.add(ReasoningPart.of(reasoning));
            }
        }
        if (text != null && !text.isEmpty()) {
            parts.add(TextPart.of(text));
        }
        for (AssistantMessage.ToolCall call : calls) {
            parts.add(new ToolCallPart(call, null, Map.of()));
        }
        return AssistantMessage.builder().parts(parts)
                .properties(Map.of(MESSAGE_SEQUENCE, messageSequence, MODEL_ITERATION, modelIteration, PARTIAL_CONTENT, partial))
                .build();
    }

    /** 恢复一次已提交的工具执行，保留其错误标志、关联的助手消息和耗时。 */
    public static ToolResponseMessage restoreToolReceipt(int messageSequence, int modelIteration, int assistantMessageSequence,
            ToolResultPart result, long durationMs) {
        return ToolResponseMessage.builder().result(result).metadata(Map.of(
                MESSAGE_SEQUENCE, messageSequence, MODEL_ITERATION, modelIteration,
                ASSISTANT_MESSAGE_SEQUENCE, assistantMessageSequence, TOOL_DURATION_MS, durationMs)).build();
    }
}
