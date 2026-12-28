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
import com.dataagent.model.plan.ExecutionPlan;
import com.dataagent.model.plan.PlanTodo;
import com.dataagent.model.plan.PlanStatus;
import com.dataagent.model.plan.PlanFeedback;
import com.dataagent.model.chat.UserAnswer;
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
    private CheckpointJsonCodec() {}

    static JSONObject encodePendingBatch(PendingToolBatch batch) {
        JSONObject encoded = JSONObject.of("question", encodeQuestion(batch.pendingQuestion()),
                "completedPrefix", batch.completedReceipts().stream().map(CheckpointJsonCodec::encodePart).toList(),
                "allowedToolNames", batch.allowedToolNames(),
                "originRunId", batch.originRunId(),
                "originAssistantSequence", batch.originAssistantMessageSequence());
        encoded.put("workflowInstanceId", batch.workflowInstanceId());
        return encoded;
    }

    static void restorePendingBatch(AgentState state, JSONObject stored) {
        JSONObject question = stored.getJSONObject("question");
        List<ToolResultPart> completedReceipts = stored.getJSONArray("completedPrefix").stream().map(JSONObject.class::cast)
                .map(part -> (ToolResultPart) decodePart(part)).toList();
        JSONArray allowedToolNames = stored.getJSONArray("allowedToolNames");
        List<String> allowed = allowedToolNames == null ? null : allowedToolNames.toJavaList(String.class);
        PendingToolBatch batch = new PendingToolBatch(decodeQuestion(question), completedReceipts,
                allowed, stored.getString("originRunId"), stored.getIntValue("originAssistantSequence"),
                stored.getString("workflowInstanceId"));
        state.setPendingToolBatch(batch);
    }

    static JSONObject encodeQuestion(PendingQuestion question) {
        return JSONObject.of("toolCallId", question.toolCallId(), "question", question.questionText(),
                "options", question.answerOptions(), "kind", question.questionKind(),
                "actions", question.allowedActions(), "allowFreeText", question.allowFreeText());
    }

    static PendingQuestion decodeQuestion(JSONObject question) {
        JSONArray actions = question.getJSONArray("actions");
        boolean allowFreeText = question.get("allowFreeText") == null || question.getBooleanValue("allowFreeText");
        return new PendingQuestion(question.getString("toolCallId"), question.getString("question"),
                question.getJSONArray("options").toJavaList(String.class), question.getString("kind"),
                actions == null ? null : actions.toJavaList(String.class), allowFreeText);
    }

    static JSONObject encodeReply(QuestionReply reply) {
        JSONObject encoded = JSONObject.of("toolCallId", reply.toolCallId(), "action", reply.selectedAction());
        if (reply.waitingRunId() != null) encoded.put("waitingRunId", reply.waitingRunId());
        return encoded;
    }

    static QuestionReply decodeReply(JSONObject reply) {
        return new QuestionReply(reply.getString("toolCallId"), reply.getString("action"), reply.getString("waitingRunId"));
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

    static ExecutionPlan decodePlan(JSONObject plan) {
        return new ExecutionPlan(plan.getString("planId"), plan.getString("originRunId"), plan.getLongValue("version"),
                plan.getString("goal"), plan.getObject("status", PlanStatus.class), plan.getString("waitingRunId"),
                plan.getJSONArray("todos").toJavaList(PlanTodo.class));
    }

    static void restorePlanData(AgentState state) {
        state.getBusinessData().computeIfPresent("executionPlan",
                (key, plan) -> decodePlan((JSONObject) plan));
        state.getBusinessData().computeIfPresent("executionPlanFeedback",
                (key, items) -> ((JSONArray) items).toJavaList(PlanFeedback.class));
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
