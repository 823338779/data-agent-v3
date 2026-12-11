package com.dataagent.runtime.helper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.agent.AgentState;
import com.dataagent.model.persistence.AgentExecutionState;
import com.dataagent.model.persistence.CheckpointState;
import tools.jackson.databind.json.JsonMapper;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.MediaPart;
import org.springframework.ai.chat.messages.part.MessagePart;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.content.Media;

/** 构造运行历史、配对工具回执，并复制模型工作状态。 */
public final class ConversationTranscript {
    /** 序列化工作流提问参数使用的共享 JSON 映射器。 */
    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();
    /** 标记某条工具回执实际未执行（如被工作流接管跳过）的属性键。 */
    public static final String TOOL_SKIPPED = "runtime.toolSkipped";
    /** 跨 Run 恢复时标记工具回执对应原始 Run 的属性键。 */
    public static final String TOOL_ORIGIN_RUN = "runtime.toolOriginRun";
    /** 旧版助手消息中的工具来源序号，保留用于历史断点兼容。 */
    public static final String TOOL_ORIGIN_SEQUENCE = "runtime.toolOriginSequence";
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

    /** 工具类不允许实例化。 */
    private ConversationTranscript() {}

    /** 从持久化快照恢复独立的运行状态，隔离消息和业务数据的后续修改。 */
    public static AgentState restoreState(CheckpointState checkpoint) {
        AgentState state = new AgentState(copyMessages(checkpoint.executionState().messages()));
        state.setPendingToolBatch(checkpoint.executionState().pendingToolBatch());
        state.getBusinessData().putAll(copyValues(checkpoint.businessData()));
        return state;
    }

    /** 深拷贝运行状态，生成可持久化的检查点。 */
    public static CheckpointState checkpoint(AgentState state) {
        return new CheckpointState(
                new AgentExecutionState(copyMessages(state.messages()), state.getPendingToolBatch()),
                copyValues(state.getBusinessData()));
    }

    /** 为指定调用生成一条成功的文本回执。 */
    public static ToolResultPart toolResult(AssistantMessage.ToolCall call, String text) {
        return ToolResultPart.of(new ToolResponseMessage.ToolResponse(call.id(), call.name(), text));
    }

    /** 工作流等待点公开为提问工具，调用 ID 与恢复现场中的待答问题一致。 */
    public static AssistantMessage workflowQuestion(PendingQuestion question) {
        // 将问题文本与可选项序列化为 ask_user 工具的标准入参 JSON。
        String arguments = JSON_MAPPER.writeValueAsString(
                Map.of("question", question.questionText(), "options", question.answerOptions()));
        // 构造一条包含单个 ask_user 工具调用的助手消息，供聊天记录与恢复逻辑复用。
        return AssistantMessage.builder().toolCalls(List.of(new AssistantMessage.ToolCall(
                question.toolCallId(), "function", "ask_user", arguments))).build();
    }

    /** 从已保存的公开正文和工具请求恢复助手消息，运行位置随消息元数据返回。 */
    public static AssistantMessage restoreAssistant(int messageSequence, int modelIteration, String text,
            List<AssistantMessage.ToolCall> calls, boolean partial) {
        return AssistantMessage.builder().content(text).toolCalls(calls)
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

    /** 复制本轮工作消息，保留工具回执的元数据。 */
    public static List<Message> copyMessages(List<Message> messages) {
        List<Message> copies = new ArrayList<>(messages.size());
        for (Message message : messages) {
            // 深拷贝每条消息的 metadata，避免快照与运行期共享同一 Map。
            Map<String, Object> metadata = copyValues(message.getMetadata());
            // Prompt.copy() 在 2.1.0 中会把工具结果降为纯文本，丢失 isError 等字段。
            copies.add(switch (message.getMessageType()) {
                case USER -> UserMessage.builder().parts(copyParts(((UserMessage) message).getParts())).metadata(metadata).build();
                case SYSTEM -> ((SystemMessage) message).mutate().metadata(metadata).build();
                case ASSISTANT -> AssistantMessage.builder().parts(copyParts(((AssistantMessage) message).getParts()))
                        .properties(metadata).build();
                case TOOL -> ToolResponseMessage.builder().parts(copyParts(((ToolResponseMessage) message).getParts()))
                        .metadata(metadata).build();
            });
        }
        return copies;
    }

    /** 文本等 part 不可变；媒体字节与工具结果内嵌的媒体需要独立副本。 */
    private static List<MessagePart> copyParts(List<MessagePart> parts) {
        return parts.stream().map(part -> {
            // 媒体消息若承载字节数组，必须克隆数组防止外部修改底层字节。
            if (part instanceof MediaPart mediaPart && mediaPart.media().getData() instanceof byte[] bytes) {
                Media media = mediaPart.media();
                Media copy = Media.builder().mimeType(media.getMimeType()).id(media.getId()).name(media.getName())
                        .data(bytes.clone()).build();
                return new MediaPart(copy, mediaPart.payload(), mediaPart.attributes());
            }
            // 工具回执内部可能嵌套媒体分片，需要递归复制其 content 列表。
            if (part instanceof ToolResultPart result) {
                return new ToolResultPart(result.id(), result.name(), copyParts(result.content()), result.isError(),
                        result.payload(), result.attributes());
            }
            // 其余不可变分片（如 TextPart、ReasoningPart）直接复用。
            return part;
        }).toList();
    }

    /** 复制状态与消息元数据中的 JSON 对象、数组，保留空值。 */
    public static Map<String, Object> copyValues(Map<String, Object> values) {
        LinkedHashMap<String, Object> copy = new LinkedHashMap<>();
        values.forEach((key, value) -> copy.put(key, copyValue(value)));
        return copy;
    }

    /** 递归深拷贝嵌套的 Map 与 List，标量对象直接返回。 */
    private static Object copyValue(Object value) {
        if (value instanceof Map<?, ?> map) {
            LinkedHashMap<String, Object> copy = new LinkedHashMap<>();
            map.forEach((key, item) -> copy.put((String) key, copyValue(item)));
            return copy;
        }
        if (value instanceof List<?> list) {
            ArrayList<Object> copy = new ArrayList<>();
            list.forEach(item -> copy.add(copyValue(item)));
            return copy;
        }
        return value;
    }

}
