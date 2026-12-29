package com.dataagent.model.agent;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.workflow.WorkflowNodeProgress;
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
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String pendingToolCallId;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private WorkflowNodeProgress node;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private ContextCompression compression;

    public AgentEvent(AgentEventType eventType, String sessionId, int modelIteration, String text,
            AgentToolCall toolCall, AgentTerminalStatus terminalStatus, PendingQuestion pendingQuestion, String pendingToolCallId) {
        this(eventType, sessionId, modelIteration, text, toolCall, terminalStatus, pendingQuestion, pendingToolCallId, null, null);
    }

    public static AgentEvent workflowNode(String sessionId, int iteration, WorkflowNodeProgress node) {
        return new AgentEvent(AgentEventType.WORKFLOW_NODE, sessionId, iteration, null, null, null, null, null, node, null);
    }

    public static AgentEvent contextCompression(String sessionId, int iteration, ContextCompression compression) {
        return new AgentEvent(AgentEventType.CONTEXT_COMPRESSION, sessionId, iteration, null, null, null, null, null, null, compression);
    }

    public static AgentEvent started(String sessionId) {
        return new AgentEvent(AgentEventType.STARTED, sessionId, 0, null, null, null, null, null);
    }

    public static AgentEvent modelStarted(String sessionId, int modelIteration) {
        return new AgentEvent(AgentEventType.MODEL_STARTED, sessionId, modelIteration, null, null, null, null, null);
    }

    public static AgentEvent reasoningDelta(String sessionId, int modelIteration, String text) {
        return new AgentEvent(AgentEventType.REASONING_DELTA, sessionId, modelIteration, text, null, null, null, null);
    }

    public static AgentEvent textDelta(String sessionId, int modelIteration, String text) {
        return new AgentEvent(AgentEventType.TEXT_DELTA, sessionId, modelIteration, text, null, null, null, null);
    }

    public static AgentEvent modelCompleted(String sessionId, int modelIteration, String text) {
        return new AgentEvent(AgentEventType.MODEL_COMPLETED, sessionId, modelIteration, text, null, null, null, null);
    }

    public static AgentEvent tool(AgentEventType eventType, String sessionId, int modelIteration, AgentToolCall toolCall) {
        return new AgentEvent(eventType, sessionId, modelIteration, null, toolCall, null, null, null);
    }

    public static AgentEvent completed(String sessionId, int modelIteration, String text,
            AgentTerminalStatus terminalStatus, PendingQuestion pendingQuestion) {
        return completed(sessionId, modelIteration, text, terminalStatus, pendingQuestion,
                pendingQuestion == null ? null : pendingQuestion.toolCallId());
    }

    public static AgentEvent completed(String sessionId, int modelIteration, String text,
            AgentTerminalStatus terminalStatus, PendingQuestion pendingQuestion, String pendingToolCallId) {
        return new AgentEvent(AgentEventType.COMPLETED, sessionId, modelIteration, text, null, terminalStatus,
                pendingQuestion, pendingToolCallId);
    }

    public static AgentEvent error(String sessionId, int modelIteration, String message) {
        return new AgentEvent(AgentEventType.ERROR, sessionId, modelIteration, message, null, AgentTerminalStatus.FAILED, null, null);
    }
}
