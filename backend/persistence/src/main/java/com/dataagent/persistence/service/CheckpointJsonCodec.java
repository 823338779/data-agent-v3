package com.dataagent.persistence.service;

import com.dataagent.model.agent.AgentState;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.alibaba.fastjson2.JSONReader;
import com.alibaba.fastjson2.JSONWriter;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.PendingToolBatch;
import com.dataagent.model.chat.QuestionReply;
import com.dataagent.model.chat.UserAnswer;
import com.dataagent.model.memory.MemoryChange;
import org.springframework.ai.chat.messages.AbstractMessage;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.MediaPart;
import org.springframework.ai.chat.messages.part.MessagePart;
import org.springframework.ai.chat.messages.part.OpaquePayload;
import org.springframework.ai.chat.messages.part.ReasoningPart;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolCallPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.chat.messages.part.UnknownPart;
import org.springframework.ai.content.Media;
import org.springframework.util.MimeType;

/** 快照和历史记录共用的 JSON 编解码，消息和片段按声明的类型恢复。 */
final class CheckpointJsonCodec {
    /** 旧版本把断点写在原批次助手消息的 metadata 里，读取时迁到 PendingToolBatch。 */
    private static final String LEGACY_PREFIX = "runtime.completedToolPrefix";
    private static final String LEGACY_ALLOWED_TOOL_NAMES = "runtime.allowedToolNames";
    private static final String LEGACY_ORIGIN_RUN = "runtime.toolOriginRun";
    private static final String LEGACY_ORIGIN_SEQUENCE = "runtime.toolOriginSequence";

    private CheckpointJsonCodec() {}

    static JSONObject encodePendingBatch(PendingToolBatch batch) {
        JSONObject stored = JSONObject.of("question", encodeQuestion(batch.pendingQuestion()),
                "completedPrefix", batch.completedReceipts().stream().map(CheckpointJsonCodec::encodePart).toList(),
                "allowedToolNames", batch.allowedToolNames(),
                "originRunId", batch.originRunId(),
                "originAssistantSequence", batch.originAssistantMessageSequence());
        if (batch.memoryChange() != null) stored.put("memoryChange", batch.memoryChange());
        return stored;
    }

    /** 新格式的 question 是对象；旧格式存的是扁平 PendingQuestion，断点在末尾助手消息的 metadata 里。 */
    static void restorePendingBatch(AgentState state, JSONObject stored) {
        if (stored.get("question") instanceof JSONObject question) {
            List<ToolResultPart> completedReceipts = stored.getJSONArray("completedPrefix").stream().map(JSONObject.class::cast)
                    .map(part -> (ToolResultPart) decodePart(part)).toList();
            JSONArray allowedToolNames = stored.getJSONArray("allowedToolNames");
            List<String> allowed = allowedToolNames == null ? null : allowedToolNames.toJavaList(String.class);
            if (allowed != null && allowed.remove("memory")) {
                allowed.addAll(List.of("memory_search", "memory_upsert", "memory_delete"));
                state.replaceMessages(restoreMemoryCalls(state.messages(), completedReceipts));
            }
            PendingToolBatch batch = new PendingToolBatch(decodeQuestion(question), completedReceipts,
                    allowed,
                    stored.getString("originRunId"), stored.getIntValue("originAssistantSequence"),
                    stored.getObject("memoryChange", MemoryChange.class));
            state.setPendingToolBatch(batch);
        } else {
            restoreLegacyPending(state, decodeQuestion(stored));
        }
    }

    /** 旧版 memory 仅在恢复断点时拆分，已完成的调用与回执继续使用原名配对。 */
    private static List<Message> restoreMemoryCalls(List<Message> messages, List<ToolResultPart> completed) {
        List<Message> restored = new ArrayList<>(messages);
        for (int index = restored.size() - 1; index >= 0; index--) {
            if (!(restored.get(index) instanceof AssistantMessage batch)) continue;
            List<MessagePart> parts = new ArrayList<>(batch.getParts());
            for (int position = 0; position < parts.size(); position++) {
                if (!(parts.get(position) instanceof ToolCallPart part)) continue;
                AssistantMessage.ToolCall call = part.toolCall();
                if (!"memory".equals(call.name()) || completed.stream().anyMatch(done -> done.id().equals(call.id()))) continue;
                if (!JSON.isValidObject(call.arguments())) continue;
                JSONObject input = JSON.parseObject(call.arguments(), JSONReader.Feature.DisableReferenceDetect);
                String name = switch (String.valueOf(input.remove("action"))) {
                    case "search" -> "memory_search";
                    case "upsert" -> "memory_upsert";
                    case "delete" -> "memory_delete";
                    default -> null;
                };
                if (name == null) continue;
                AssistantMessage.ToolCall updated = new AssistantMessage.ToolCall(call.id(), call.type(), name, write(input));
                parts.set(position, new ToolCallPart(updated, part.payload(), part.attributes()));
            }
            restored.set(index, AssistantMessage.builder().parts(parts).properties(batch.getMetadata()).build());
            break;
        }
        return restored;
    }

    static JSONObject encodeQuestion(PendingQuestion question) {
        JSONObject stored = JSONObject.of("toolCallId", question.toolCallId(), "question", question.questionText(),
                "options", question.answerOptions(), "kind", question.questionKind(),
                "actions", question.allowedActions(), "allowFreeText", question.allowFreeText());
        if (question.confirmationId() != null) stored.put("confirmationId", question.confirmationId());
        return stored;
    }

    static PendingQuestion decodeQuestion(JSONObject question) {
        JSONArray actions = question.getJSONArray("actions");
        boolean allowFreeText = question.get("allowFreeText") == null || question.getBooleanValue("allowFreeText");
        return new PendingQuestion(question.getString("toolCallId"), question.getString("question"),
                question.getJSONArray("options").toJavaList(String.class), question.getString("kind"),
                actions == null ? null : actions.toJavaList(String.class), allowFreeText, question.getString("confirmationId"));
    }

    static JSONObject encodeReply(QuestionReply reply) {
        JSONObject stored = JSONObject.of("toolCallId", reply.toolCallId(), "action", reply.selectedAction());
        if (reply.confirmationId() != null) stored.put("confirmationId", reply.confirmationId());
        return stored;
    }

    static QuestionReply decodeReply(JSONObject reply) {
        return new QuestionReply(reply.getString("toolCallId"), reply.getString("action"), reply.getString("confirmationId"));
    }

    static JSONObject encodeAnswer(UserAnswer answer) {
        return JSONObject.of("feedback", answer.questionReply() == null ? null : encodeReply(answer.questionReply()),
                "text", answer.answerText(), "receivedAt", answer.receivedAt());
    }

    static UserAnswer decodeAnswer(JSONObject answer) {
        JSONObject reply = answer.getJSONObject("feedback");
        return new UserAnswer(reply == null ? null : decodeReply(reply),
                answer.getString("text"), answer.getString("receivedAt"));
    }

    static void restoreLegacyPending(AgentState state, PendingQuestion question) {
        List<Message> restoredMessages = new ArrayList<>(state.messages());
        AssistantMessage legacyToolCallMessage = (AssistantMessage) restoredMessages.get(restoredMessages.size() - 1);
        Map<String, Object> metadata = new LinkedHashMap<>(legacyToolCallMessage.getMetadata());
        List<ToolResultPart> completedReceipts = new ArrayList<>();
        if (metadata.remove(LEGACY_PREFIX) instanceof List<?> entries) {
            for (Object item : entries) {
                Map<?, ?> entry = (Map<?, ?>) item;
                completedReceipts.add(new ToolResultPart((String) entry.get("id"), (String) entry.get("name"),
                        List.of(TextPart.of((String) entry.get("text"))), Boolean.TRUE.equals(entry.get("error")), null, Map.of()));
            }
        }
        List<String> allowedToolNames = metadata.remove(LEGACY_ALLOWED_TOOL_NAMES) instanceof List<?> names
                ? names.stream().map(String.class::cast).toList() : null;
        String originRunId = (String) metadata.remove(LEGACY_ORIGIN_RUN);
        Object originAssistantMessageSequence = metadata.remove(LEGACY_ORIGIN_SEQUENCE);
        restoredMessages.set(restoredMessages.size() - 1, AssistantMessage.builder().parts(legacyToolCallMessage.getParts()).properties(metadata).build());
        PendingToolBatch batch = new PendingToolBatch(question, completedReceipts, allowedToolNames, originRunId,
                originAssistantMessageSequence == null ? 0 : ((Number) originAssistantMessageSequence).intValue());
        state.replaceMessages(restoredMessages);
        state.setPendingToolBatch(batch);
    }

    static String write(Object value) {
        Object normalized = mapDecimals(value, number -> {
            BigDecimal decimal = new BigDecimal(number.toString());
            return decimal.setScale(Math.max(1, decimal.scale()));
        });
        return JSON.toJSONString(normalized, JSONWriter.Feature.WriteNulls, JSONWriter.Feature.WriteBigDecimalAsPlain);
    }

    static JSONObject readObject(String json) {
        return (JSONObject) mapDecimals(JSON.parseObject(json, JSONReader.Feature.DisableReferenceDetect), Number::doubleValue);
    }

    static List<Message> readMessages(String json) {
        JSONArray messages = (JSONArray) mapDecimals(
                JSON.parseArray(json, JSONReader.Feature.DisableReferenceDetect), Number::doubleValue);

        return readMessages(messages);
    }

    static List<Message> readMessages(JSONArray messages) {
        return messages.stream().map(JSONObject.class::cast).map(CheckpointJsonCodec::decodeMessage).toList();
    }

    static JSONObject encodeMessage(Message message) {
        JSONObject node = encodeMessageBody(message);
        // 内部快照用角色恢复消息类型；公开历史的消息角色另由历史表保存。
        node.put("role", message.getMessageType().name());
        return node;
    }

    static JSONObject encodeMessageBody(Message message) {
        JSONObject node = JSONObject.of("metadata", message.getMetadata());
        if (message instanceof SystemMessage) node.put("text", message.getText());
        else node.put("parts", ((AbstractMessage) message).getParts().stream().map(CheckpointJsonCodec::encodePart).toList());
        return node;
    }

    private static Message decodeMessage(JSONObject json) {
        return decodeMessage(MessageType.valueOf(json.getString("role")), json);
    }

    static Message decodeMessage(MessageType role, JSONObject json) {
        Map<String, Object> metadata = json.getJSONObject("metadata");
        // 按角色重建消息对象，工具响应不能被降级成一段普通助手文本。
        return switch (role) {
            case SYSTEM -> SystemMessage.builder().text(json.getString("text")).metadata(metadata).build();
            case USER -> UserMessage.builder().parts(decodeParts(json, "parts")).metadata(metadata).build();
            case ASSISTANT -> AssistantMessage.builder().parts(decodeParts(json, "parts")).properties(metadata).build();
            case TOOL -> ToolResponseMessage.builder().parts(decodeParts(json, "parts")).metadata(metadata).build();
        };
    }

    private static JSONObject encodePart(MessagePart part) {
        JSONObject node;
        if (part instanceof TextPart text) {
            node = JSONObject.of("type", "text", "text", text.text());
        } else if (part instanceof ReasoningPart reasoning) {
            node = JSONObject.of("type", "reasoning", "text", reasoning.text(), "summary", reasoning.summary());
        // 调用 ID、名称和原参数需要逐项保留，续答才可对齐原工具协议。
        } else if (part instanceof ToolCallPart request) {
            AssistantMessage.ToolCall call = request.toolCall();
            node = JSONObject.of("type", "tool_call", "id", call.id(), "callType", call.type(),
                    "name", call.name(), "arguments", call.arguments());
        // 工具错误标志和内容分开保存；未执行标记随后随属性一并往返。
        } else if (part instanceof ToolResultPart result) {
            node = JSONObject.of("type", "tool_result", "id", result.id(), "name", result.name(), "error",
                    result.isError(), "content", result.content().stream().map(CheckpointJsonCodec::encodePart).toList());
        } else if (part instanceof MediaPart attachment) {
            Media media = attachment.media();
            JSONObject mediaData = media.getData() instanceof byte[] bytes
                    ? JSONObject.of("base64", Base64.getEncoder().encodeToString(bytes))
                    : JSONObject.of("location", media.getData().toString());
            node = JSONObject.of("type", "media", "mimeType", media.getMimeType().toString(),
                    "id", media.getId(), "name", media.getName(), "media", mediaData);
        } else if (part instanceof UnknownPart unknown) {
            node = JSONObject.of("type", "unknown", "provider", unknown.provider(), "kind", unknown.kind(),
                    "rawJson", unknown.rawJson());
        } else {
            throw new IllegalArgumentException("不支持的 checkpoint 消息片段：" + part.getClass().getSimpleName());
        }
        node.put("attributes", part.attributes());
        if (part.payload() != null) {
            OpaquePayload payload = part.payload();
            node.put("payload", JSONObject.of("provider", payload.provider(), "kind", payload.kind(), "data", payload.data()));
        }
        return node;
    }

    private static MessagePart decodePart(JSONObject json) {
        Map<String, String> attributes = new LinkedHashMap<>();
        json.getJSONObject("attributes").forEach((key, value) -> attributes.put(key, (String) value));
        JSONObject storedPayload = json.getJSONObject("payload");
        OpaquePayload payload = storedPayload == null ? null : new OpaquePayload(storedPayload.getString("provider"),
                storedPayload.getString("kind"), storedPayload.getString("data"));
        return switch (json.getString("type")) {
            case "text" -> new TextPart(json.getString("text"), payload, attributes);
            case "reasoning" -> new ReasoningPart(json.getString("text"), json.getString("summary"), payload, attributes);
            case "tool_call" -> new ToolCallPart(new AssistantMessage.ToolCall(json.getString("id"), json.getString("callType"),
                    json.getString("name"), json.getString("arguments")), payload, attributes);
            case "tool_result" -> new ToolResultPart(json.getString("id"), json.getString("name"), decodeParts(json, "content"),
                    json.getBooleanValue("error"), payload, attributes);
            case "media" -> new MediaPart(decodeMedia(json), payload, attributes);
            case "unknown" -> new UnknownPart(json.getString("provider"), json.getString("kind"), json.getString("rawJson"),
                    payload, attributes);
            default -> throw new IllegalArgumentException("不支持的 checkpoint 消息片段类型：" + json.getString("type"));
        };
    }

    private static List<MessagePart> decodeParts(JSONObject json, String key) {
        return json.getJSONArray(key).stream().map(JSONObject.class::cast).map(CheckpointJsonCodec::decodePart).toList();
    }

    private static Media decodeMedia(JSONObject json) {
        JSONObject data = json.getJSONObject("media");
        Media.Builder media = Media.builder().mimeType(MimeType.valueOf(json.getString("mimeType")))
                .id(json.getString("id")).name(json.getString("name"));
        return (data.containsKey("base64") ? media.data(Base64.getDecoder().decode(data.getString("base64")))
                : media.data(data.getString("location"))).build();
    }

    /** PostgreSQL JSONB 会展开指数；保留小数位使整数与有限浮点数在读取时仍然可区分。 */
    private static Object mapDecimals(Object value, Function<Number, Number> convert) {
        if (value instanceof Double || value instanceof Float || value instanceof BigDecimal) {
            return convert.apply((Number) value);
        }
        if (value instanceof Map<?, ?> map) {
            JSONObject copy = new JSONObject(map.size());
            map.forEach((key, item) -> copy.put((String) key, mapDecimals(item, convert)));
            return copy;
        }
        if (value instanceof List<?> list) {
            return new JSONArray(list.stream().map(item -> mapDecimals(item, convert)).toList());
        }
        return value;
    }
}
