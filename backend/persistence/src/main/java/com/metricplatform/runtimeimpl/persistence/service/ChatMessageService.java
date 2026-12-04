package com.metricplatform.runtimeimpl.persistence.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.metricplatform.runtimeimpl.agent.ConversationTranscript;
import com.metricplatform.runtimeimpl.persistence.entity.ChatMessageEntity;
import com.metricplatform.runtimeimpl.persistence.mapper.ChatMessageMapper;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

/** 消息行与存储接口之间的映射，以及固定会话的批量读取。 */
@Service
public class ChatMessageService extends ServiceImpl<ChatMessageMapper, ChatMessageEntity> {
    /** 通过所属运行筛选消息，参数为绑定的会话 ID。 */
    private static final String BY_SESSION =
            "SELECT 1 FROM chat_run WHERE chat_run.run_id = chat_message.run_id AND chat_run.session_id = {0}";

    /** calls_json 沿用早期版本的 id、name、arguments 三个字段。 */
    private static final JsonMapper JSON = JsonMapper.builder().build();

    public void appendUser(String runId, UserMessage question) {
        insertMessage(newRow(runId, 0, 0, MessageType.USER, question.getText()));
    }

    public void appendAssistant(String runId, int sequence, int iteration, AssistantMessage assistant, boolean partial) {
        // 只落库公开正文和工具请求，隐藏推理及模型提供方的私有元数据不写入历史。
        ChatMessageEntity row = newRow(runId, sequence, iteration, MessageType.ASSISTANT, assistant.getText());
        row.setPartialContent(partial);
        if (assistant.hasToolCalls()) row.setToolCallsJson(encodeToolCalls(assistant));
        insertMessage(row);
    }

    public void appendToolResult(String runId, int sequence, int iteration, int assistantSequence,
            ToolResultPart result, long durationMs) {
        ChatMessageEntity row = newRow(runId, sequence, iteration, MessageType.TOOL, result.toToolResponse().responseData());
        row.setAssistantMessageSequence(assistantSequence);
        row.setToolCallId(result.id());
        row.setToolName(result.name());
        row.setToolSucceeded(!result.isError());
        row.setToolDurationMs(durationMs);
        insertMessage(row);
    }

    private static ChatMessageEntity newRow(String runId, int sequence, int iteration, MessageType role, String content) {
        ChatMessageEntity row = new ChatMessageEntity();
        row.setMessageId(UUID.randomUUID().toString());
        row.setRunId(runId);
        row.setMessageSequence(sequence);
        row.setModelIteration(iteration);
        row.setRole(role.getValue());
        row.setContent(content);
        return row;
    }

    private void insertMessage(ChatMessageEntity row) {
        if (!save(row)) throw new IllegalStateException("消息未保存");
    }

    /** 旧会话也按相同的列和值恢复成 Spring AI 消息，工具错误和运行位置随回执一并恢复。 */
    public static Message toMessage(ChatMessageEntity row) {
        return switch (row.getRole()) {
            case "user" -> new UserMessage(row.getContent());
            case "assistant" -> ConversationTranscript.restoreAssistant(row.getMessageSequence(), row.getModelIteration(),
                    row.getContent(), decodeToolCalls(row.getToolCallsJson()), row.isPartialContent());
            case "tool" -> ConversationTranscript.restoreToolReceipt(row.getMessageSequence(), row.getModelIteration(),
                    row.getAssistantMessageSequence(), new ToolResultPart(row.getToolCallId(), row.getToolName(),
                            List.of(TextPart.of(row.getContent())), !row.getToolSucceeded(), null, Map.of()),
                    row.getToolDurationMs());
            default -> throw new IllegalStateException("未知的历史消息角色：" + row.getRole());
        };
    }

    private static String encodeToolCalls(AssistantMessage assistant) {
        var calls = JSON.createArrayNode();
        for (var call : assistant.getToolCalls()) {
            calls.addObject().put("id", call.id()).put("name", call.name()).put("arguments", call.arguments());
        }
        return JSON.writeValueAsString(calls);
    }

    private static List<AssistantMessage.ToolCall> decodeToolCalls(String storedJson) {
        if (storedJson == null) return List.of();
        List<AssistantMessage.ToolCall> calls = new ArrayList<>();
        for (var call : JSON.readTree(storedJson)) {
            calls.add(new AssistantMessage.ToolCall(call.required("id").asString(), "function",
                    call.required("name").asString(), call.path("arguments").asString(null)));
        }
        return calls;
    }

    public List<ChatMessageEntity> forSession(String sessionId) {
        // 绑定 sessionId 后一次读取，避免按 Run 逐条查消息或把整个历史的 ID 拼成 IN 列表。
        return lambdaQuery().exists(BY_SESSION, sessionId)
                .orderByAsc(ChatMessageEntity::getRunId, ChatMessageEntity::getMessageSequence).list();
    }
}
