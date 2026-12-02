package com.datagent.persistence;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;

/** PostgreSQL 会话记录及浏览器回放共用的 JSON 格式。 */
public record SessionMessage(String role, String content, List<ToolCall> calls, String toolCallId, Boolean success) {
    public static final String USER = "user";
    public static final String ASSISTANT = "assistant";
    public static final String TOOL = "tool";
    public static final String SYSTEM = "system";

    /** 原始调用 ID、注册工具名和未经重新编码的 JSON 参数。 */
    public record ToolCall(String id, String name, String arguments) {
        public ToolResultPart resultPart(String text, boolean success) {
            return new ToolResultPart(id, name, List.of(TextPart.of(text)), !success, null, Map.of());
        }
    }

    public static SessionMessage user(String text) {
        return new SessionMessage(USER, text, List.of(), null, null);
    }

    public static SessionMessage assistant(String text, List<ToolCall> calls) {
        return new SessionMessage(ASSISTANT, text, List.copyOf(calls), null, null);
    }

    public static SessionMessage assistant(AssistantMessage message) {
        return assistant(message.getText(), message.getToolCalls().stream()
                .map(call -> new ToolCall(call.id(), call.name(), call.arguments())).toList());
    }

    public static SessionMessage result(ToolCall call, String json, boolean success) {
        return new SessionMessage(TOOL, json, List.of(), call.id(), success);
    }

    public static SessionMessage result(ToolResultPart part) {
        return new SessionMessage(TOOL, part.toToolResponse().responseData(), List.of(), part.id(), !part.isError());
    }

    /** 保留每行的原始位置，并从同一批助手调用中还原回执的工具名称。 */
    public static List<Message> toSpring(List<SessionMessage> rows) {
        List<Message> messages = new ArrayList<>(rows.size());
        Map<String, ToolCall> pending = new HashMap<>();
        for (SessionMessage row : rows) {
            if (!TOOL.equals(row.role())) pending.clear();
            switch (row.role()) {
                case USER -> messages.add(new UserMessage(row.content()));
                case SYSTEM -> messages.add(new SystemMessage(row.content()));
                case ASSISTANT -> {
                    List<AssistantMessage.ToolCall> calls = new ArrayList<>(row.calls().size());
                    for (ToolCall call : row.calls()) {
                        pending.put(call.id(), call);
                        calls.add(new AssistantMessage.ToolCall(call.id(), "function", call.name(), call.arguments()));
                    }
                    messages.add(AssistantMessage.builder().content(row.content()).toolCalls(calls).build());
                }
                case TOOL -> {
                    ToolCall call = pending.remove(row.toolCallId());
                    if (call == null) throw new IllegalArgumentException("工具回执缺少对应调用：" + row.toolCallId());
                    var part = call.resultPart(row.content(), Boolean.TRUE.equals(row.success()));
                    messages.add(ToolResponseMessage.builder().result(part).build());
                }
                default -> throw new IllegalArgumentException("不支持的会话消息角色：" + row.role());
            }
        }
        return List.copyOf(messages);
    }
}
