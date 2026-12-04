package com.metricplatform.runtimeimpl.helper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.metricplatform.runtimeimpl.persistence.ConversationRun;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.ToolResultPart;

/** 用 Spring AI 消息保存运行记录，并按模型的工具协议回放已确认的历史。 */
public final class ConversationTranscript {
    /** 消息在一次运行中的写入序号，0 留给用户提问。 */
    public static final String MESSAGE_SEQUENCE = "messageSequence";
    /** 生成助手正文或发起工具调用的模型轮次。 */
    public static final String MODEL_ITERATION = "modelIteration";
    /** 取消或失败时保存的可见正文，只供界面展示。 */
    public static final String PARTIAL_CONTENT = "partialContent";
    /** 工具请求所在的助手消息序号，用来区分跨轮复用的调用 ID。 */
    public static final String ASSISTANT_SEQUENCE = "assistantMessageSequence";
    /** 这条工具回执对应的执行耗时，单位为毫秒。 */
    public static final String TOOL_DURATION_MS = "toolDurationMs";

    private ConversationTranscript() {}

    /** 从已保存的公开正文和工具请求恢复助手消息，运行位置随消息元数据返回。 */
    public static AssistantMessage restoreAssistant(int sequence, int iteration, String text,
            List<AssistantMessage.ToolCall> calls, boolean partial) {
        return AssistantMessage.builder().content(text).toolCalls(calls)
                .properties(Map.of(MESSAGE_SEQUENCE, sequence, MODEL_ITERATION, iteration, PARTIAL_CONTENT, partial))
                .build();
    }

    /** 恢复一次已提交的工具执行，保留其错误标志、关联的助手消息和耗时。 */
    public static ToolResponseMessage restoreToolReceipt(int sequence, int iteration, int assistantSequence,
            ToolResultPart result, long durationMs) {
        return ToolResponseMessage.builder().result(result).metadata(Map.of(
                MESSAGE_SEQUENCE, sequence, MODEL_ITERATION, iteration,
                ASSISTANT_SEQUENCE, assistantSequence, TOOL_DURATION_MS, durationMs)).build();
    }

    /** 每条持久化工具消息含一个回执，按发起调用的助手消息序号和工具调用 ID 配对。 */
    public static Map<Integer, Map<String, ToolResponseMessage>> indexToolResults(ConversationRun run) {
        return indexToolResults(run.getMessages());
    }

    private static Map<Integer, Map<String, ToolResponseMessage>> indexToolResults(List<Message> messages) {
        Map<Integer, Map<String, ToolResponseMessage>> results = new HashMap<>();
        for (Message message : messages) {
            if (message instanceof ToolResponseMessage receipt) {
                int assistantSequence = (int) receipt.getMetadata().get(ASSISTANT_SEQUENCE);
                results.computeIfAbsent(assistantSequence, key -> new HashMap<>())
                        .put(receipt.getResults().get(0).id(), receipt);
            }
        }
        return results;
    }

    /** 复制本轮工作消息，保留工具回执的元数据。 */
    public static List<Message> copyMessages(List<Message> messages) {
        List<Message> copies = new ArrayList<>(messages.size());
        for (Message message : messages) {
            var metadata = copyValues(message.getMetadata());
            // Prompt.copy() 在 2.1.0 中会把工具结果降为纯文本，丢失 isError 等字段。
            copies.add(switch (message.getMessageType()) {
                case USER -> UserMessage.builder().parts(((UserMessage) message).getParts()).metadata(metadata).build();
                case SYSTEM -> ((SystemMessage) message).mutate().metadata(metadata).build();
                case ASSISTANT -> ((AssistantMessage) message).mutate().properties(metadata).build();
                case TOOL -> ((ToolResponseMessage) message).mutate()
                        .metadata(metadata).build();
            });
        }
        return copies;
    }

    /** 复制状态与消息元数据中的 JSON 对象、数组，保留空值。 */
    public static Map<String, Object> copyValues(Map<String, Object> values) {
        var copy = new LinkedHashMap<String, Object>();
        values.forEach((key, value) -> copy.put(key, copyValue(value)));
        return copy;
    }

    private static Object copyValue(Object value) {
        if (value instanceof Map<?, ?> map) {
            var copy = new LinkedHashMap<String, Object>();
            map.forEach((key, item) -> copy.put((String) key, copyValue(item)));
            return copy;
        }
        if (value instanceof List<?> list) {
            var copy = new ArrayList<>();
            list.forEach(item -> copy.add(copyValue(item)));
            return copy;
        }
        return value;
    }

    public static List<Message> replay(List<ConversationRun> runs) {
        List<Message> history = new ArrayList<>();
        for (ConversationRun run : runs) {
            history.addAll(replayTurn(run.getMessages()));
        }
        return history;
    }

    /** 回放一轮或该轮在 checkpoint 之后的部分，只有确认的助手输出参与续问。 */
    public static List<Message> replayTurn(List<Message> messages) {
        List<Message> turn = new ArrayList<>();
        var receipts = indexToolResults(messages);
        for (Message message : messages) {
            if (message instanceof UserMessage) {
                turn.add(message);
            } else if (message instanceof AssistantMessage assistant
                    && !Boolean.TRUE.equals(assistant.getMetadata().get(PARTIAL_CONTENT))) {
                var calls = assistant.getToolCalls();
                var matched = receipts.getOrDefault(assistant.getMetadata().get(MESSAGE_SEQUENCE), Map.of());
                // 模型需要整批回执，缺少任意一项时跳过该批请求及结果。
                if (calls.stream().anyMatch(call -> !matched.containsKey(call.id()))) continue;
                turn.add(AssistantMessage.builder().content(assistant.getText()).toolCalls(calls).build());
                if (!calls.isEmpty()) {
                    turn.add(ToolResponseMessage.builder().results(calls.stream()
                            .map(call -> matched.get(call.id()).getResults().get(0)).toList()).build());
                }
            }
        }
        return turn.stream().anyMatch(AssistantMessage.class::isInstance) ? turn : List.of();
    }
}
