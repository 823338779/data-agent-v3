package com.dataagent.runtime.helper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;

/** 原批次已确认的文本回执；位置由前序回执数量决定。 */
public record LegacyToolBatchMetadata(List<ToolResultPart> receipts) {
    /** 旧版快照中保存已完成前序回执列表的元数据键。 */
    private static final String PREFIX = "runtime.completedToolPrefix";
    /** 旧版快照中保存暂停时允许工具名称清单的元数据键。 */
    public static final String ALLOWED_TOOL_NAMES = "runtime.allowedToolNames";

    /** 紧凑构造器：冻结回执列表，防止外部后续修改。 */
    public LegacyToolBatchMetadata {
        receipts = List.copyOf(receipts);
    }

    // 用 JSON 可往返的字段重建前序结果，不从公开聊天历史猜测节点内部执行状态。
    public static LegacyToolBatchMetadata read(AssistantMessage batch) {
        List<ToolResultPart> receipts = new ArrayList<>();
        // 从旧版消息元数据中逐条还原已完成的工具回执。
        if (batch.getMetadata().get(PREFIX) instanceof List<?> prefix) {
            for (Object item : prefix) {
                Map<?, ?> entry = (Map<?, ?>) item;
                receipts.add(new ToolResultPart((String) entry.get("id"), (String) entry.get("name"),
                        List.of(TextPart.of((String) entry.get("text"))), Boolean.TRUE.equals(entry.get("error")), null, Map.of()));
            }
        }
        return new LegacyToolBatchMetadata(receipts);
    }

    /** 将已完成的前序回执列表以扁平 Map 形式写入消息元数据。 */
    public void write(Map<String, Object> metadata) {
        metadata.put(PREFIX, receipts.stream().map(receipt -> Map.of("id", receipt.id(), "name", receipt.name(),
                "text", receipt.toToolResponse().responseData(), "error", receipt.isError())).toList());
    }

    // 按断点恢复后清除内部元数据，模型只接收正常的调用和响应。
    public static Map<String, Object> modelMetadata(AssistantMessage batch) {
        Map<String, Object> metadata = new LinkedHashMap<>(batch.getMetadata());
        metadata.remove(PREFIX);
        metadata.remove(ALLOWED_TOOL_NAMES);
        metadata.remove(ConversationTranscript.TOOL_ORIGIN_RUN);
        metadata.remove(ConversationTranscript.TOOL_ORIGIN_SEQUENCE);
        return metadata;
    }

    /** 为指定工具调用构造一条成功的文本回执分片。 */
    public static ToolResultPart result(AssistantMessage.ToolCall call, String text) {
        return ToolResultPart.of(new ToolResponseMessage.ToolResponse(call.id(), call.name(), text));
    }

    /** 校验前序回执与当前待答问题在原工具批次中的位置严格吻合。 */
    public void requireQuestion(AssistantMessage batch, String callId) {
        List<AssistantMessage.ToolCall> calls = batch.getToolCalls();
        // 回执必须连续对应原批次的前缀；第一个未完成位置必须是当前问题。
        for (int i = 0; i < receipts.size(); i++) {
            if (i >= calls.size() || !receipts.get(i).id().equals(calls.get(i).id())) {
                throw new IllegalStateException("已完成回执与原批次不匹配");
            }
        }
        // 紧跟前序回执之后的调用必须正好是本次等待回答的 ask_user 调用 ID。
        if (receipts.size() >= calls.size() || !calls.get(receipts.size()).id().equals(callId)) {
            throw new IllegalStateException("待答断点与原调用不匹配");
        }
    }
}
