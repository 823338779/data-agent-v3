package com.dataagent.model.agent;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.dataagent.model.chat.PendingQuestion;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 一次 SSE 事件，描述当前提问中模型或工具的执行进度。 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class AgentEvent {
    /** 事件类型，与 SSE 的 event 名称一致。 */
    @JsonProperty("type")
    private AgentEventType eventType;
    /** 接收此次更新的会话 ID。 */
    private String sessionId;
    /** 模型调用轮次，从 1 开始；运行开始事件为 0。 */
    @JsonProperty("iteration")
    private int modelIteration;
    /** 按事件类型承载正文增量、本轮完整正文或公开错误说明。 */
    private String text;
    /** 工具开始或完成时返回的调用详情。 */
    @JsonProperty("tool")
    private AgentToolCall toolCall;
    /** 终止事件中的运行结果；过程事件取 null。 */
    @JsonProperty("status")
    private AgentTerminalStatus terminalStatus;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private PendingQuestion pendingQuestion;
}
