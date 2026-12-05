package com.metricplatform.runtimeimpl.agent;

import java.util.Map;

import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.part.ToolResultPart;

/** 工具执行结果；错误状态同时写入模型可见的工具回执。 */
public class ToolCallResponse {
    public static final String SUCCESS_STATUS = "SUCCESS";
    private static final String ERROR_STATUS = "error";

    private final String result;
    private final String toolName;
    private final String toolCallId;
    private final String status;
    private final Map<String, Object> metadata;

    public ToolCallResponse(String result, String toolName, String toolCallId) {
        this(result, toolName, toolCallId, null, Map.of());
    }

    public ToolCallResponse(String result, String toolName, String toolCallId, String status,
                            Map<String, Object> metadata) {
        this.result = result;
        this.toolName = toolName;
        this.toolCallId = toolCallId;
        this.status = status;
        this.metadata = Map.copyOf(metadata);
    }

    public static ToolCallResponse of(String toolCallId, String toolName, String result) {
        return new ToolCallResponse(result, toolName, toolCallId);
    }

    public static ToolCallResponse success(String toolCallId, String toolName, String result) {
        return new ToolCallResponse(result, toolName, toolCallId, SUCCESS_STATUS, Map.of());
    }

    public static ToolCallResponse error(String toolCallId, String toolName, String errorMessage) {
        return new ToolCallResponse("Error: " + errorMessage, toolName, toolCallId, ERROR_STATUS,
                Map.of("error", true, "errorMessage", errorMessage));
    }

    public static ToolCallResponse error(String toolCallId, String toolName, Throwable cause) {
        String message = cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage();
        return error(toolCallId, toolName, message);
    }

    public String getResult() {
        return result;
    }

    public String getToolName() {
        return toolName;
    }

    public String getToolCallId() {
        return toolCallId;
    }

    public String getStatus() {
        return status;
    }

    public Map<String, Object> getMetadata() {
        return metadata;
    }

    public boolean isError() {
        return ERROR_STATUS.equals(status);
    }

    public ToolResponseMessage.ToolResponse toToolResponse() {
        return new ToolResponseMessage.ToolResponse(toolCallId, toolName, result);
    }

    public ToolResultPart toToolResultPart() {
        ToolResultPart part = ToolResultPart.of(toToolResponse());
        return isError() ? new ToolResultPart(part.id(), part.name(), part.content(), true,
                part.payload(), part.attributes()) : part;
    }
}
