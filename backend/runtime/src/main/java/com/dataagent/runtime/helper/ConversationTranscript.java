package com.dataagent.runtime.helper;

import com.dataagent.model.agent.AgentLoopState;
import com.dataagent.model.chat.PendingToolBatch;
import com.dataagent.model.workflow.PausedAgentNode;
import com.dataagent.model.workflow.WorkflowSnapshot;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.MediaPart;
import org.springframework.ai.chat.messages.part.MessagePart;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.content.Media;

/** 构造运行历史、配对工具回执，并递归深拷贝快照链表状态。 */
public final class ConversationTranscript {
    /** 标记某条工具回执实际未执行（如被跳过）的属性键。 */
    public static final String TOOL_SKIPPED = "runtime.toolSkipped";
    /** 跨 Run 恢复时标记工具回执对应原始 Run 的属性键。 */
    public static final String TOOL_ORIGIN_RUN = "runtime.toolOriginRun";

    /** 工具类不允许实例化。 */
    private ConversationTranscript() {}

    /** 两份状态需要独立修改时，隔离消息、已完成回执以及下一跳工作流快照链表的内容。 */
    public static AgentLoopState copyState(AgentLoopState source) {
        AgentLoopState copy = new AgentLoopState(copyMessages(source.messages()));
        copy.setStopCode(source.getStopCode());
        PendingToolBatch pending = source.getPendingToolBatch();
        if (pending != null) {
            List<ToolResultPart> receipts = pending.completedReceipts().stream()
                    .map(ConversationTranscript::copyReceipt).toList();
            copy.setPendingToolBatch(new PendingToolBatch(pending.origin(), receipts, pending.pendingQuestion()));
        }
        if (source.getActiveWorkflow() != null) {
            copy.setActiveWorkflow(copyWorkflow(source.getActiveWorkflow()));
        }
        return copy;
    }

    private static WorkflowSnapshot copyWorkflow(WorkflowSnapshot source) {
        PausedAgentNode paused = source.pausedAgent() == null ? null
                : new PausedAgentNode(source.pausedAgent().agentName(), copyState(source.pausedAgent().agentState()));
        return new WorkflowSnapshot(source.instanceId(), source.instanceVersion(), source.workflowName(),
                source.definitionVersion(), source.nodeId(), source.nodeVisitId(),
                copyValues(source.variables()), paused, source.humanQuestion());
    }

    /** 为指定调用生成一条成功的文本回执。 */
    public static ToolResultPart toolResult(AssistantMessage.ToolCall call, String text) {
        return ToolResultPart.of(new ToolResponseMessage.ToolResponse(call.id(), call.name(), text));
    }

    /** 复制本轮工作消息，保留工具回执的元数据。 */
    private static List<Message> copyMessages(List<Message> messages) {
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
            if (part instanceof ToolResultPart result) return copyReceipt(result);
            // 其余不可变分片（如 TextPart、ReasoningPart）直接复用。
            return part;
        }).toList();
    }

    private static ToolResultPart copyReceipt(ToolResultPart result) {
        return new ToolResultPart(result.id(), result.name(), copyParts(result.content()), result.isError(),
                result.payload(), result.attributes());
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
