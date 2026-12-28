package com.dataagent.runtime.agent;

import com.dataagent.model.tool.BatchStopSignal;
import java.util.ArrayList;
import java.util.List;
import lombok.Getter;
import lombok.experimental.Accessors;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.part.MessagePart;
import org.springframework.ai.chat.messages.part.ReasoningPart;
import org.springframework.ai.chat.messages.part.TextPart;

/** 保存本次 Run 的可变输出游标、流式缓存与批中止信号，不持有不可变上下文或嵌套对话历史。 */
@Accessors(fluent = true)
public final class RunState {
    /** 本 Run 下一条公开消息的写入序号。 */
    @Getter private int nextSequence = 1;
    /** 本 Run 当前模型轮次。 */
    @Getter private int modelIteration;
    private final StringBuffer partialText = new StringBuffer();
    private final StringBuffer partialReasoning = new StringBuffer();
    /** 工具拦截器或执行器发出的通用批次中止信号，仅本次 Run 有效。 */
    @Getter private BatchStopSignal batchStop;

    /** 记录本次 Run 中止后续工具批次的通用信号。 */
    public void stopBatch(BatchStopSignal signal) {
        this.batchStop = signal;
    }

    /** 主 Agent 汇总阶段是否因批次中止信号被禁止继续调用工具。 */
    public boolean rootToolsDisabled() {
        return batchStop != null && batchStop.disableRootTools();
    }

    /** 在调用模型前推进并返回本次调用的轮次。 */
    int nextModelIteration() {
        return ++modelIteration;
    }

    /** 公开消息或回执写入成功后推进序号。 */
    public void advanceSequence() {
        nextSequence++;
    }

    /** 缓存已公开的思考过程增量，失败时可保存已有思考。 */
    void appendPartialReasoning(String text) {
        partialReasoning.append(text);
    }

    /** 缓存已公开的正文增量，失败时可保存已有正文。 */
    void appendPartialText(String text) {
        partialText.append(text);
    }

    /** 完整助手消息写入成功后清理同一段流式缓存。 */
    public void clearPartialText() {
        partialText.setLength(0);
        partialReasoning.setLength(0);
    }

    /** 收尾时读取尚未写入的公开思考与正文，不清除缓存。 */
    AssistantMessage partialAssistantMessage() {
        if (partialReasoning.isEmpty() && partialText.isEmpty()) {
            return null;
        }
        List<MessagePart> parts = new ArrayList<>(2);
        if (!partialReasoning.isEmpty()) {
            parts.add(ReasoningPart.of(partialReasoning.toString()));
        }
        if (!partialText.isEmpty()) {
            parts.add(TextPart.of(partialText.toString()));
        }
        return AssistantMessage.builder().parts(parts).build();
    }
}
