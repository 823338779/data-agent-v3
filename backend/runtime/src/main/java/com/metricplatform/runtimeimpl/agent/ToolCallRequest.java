package com.metricplatform.runtimeimpl.agent;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import org.springframework.ai.chat.messages.AssistantMessage;

/** 单次工具调用及其运行上下文。 */
public class ToolCallRequest {
    private final String toolName;
    private final String arguments;
    private final String toolCallId;
    private final Map<String, Object> context;
    private final ToolCallExecutionContext executionContext;

    public ToolCallRequest(String toolName, String arguments, String toolCallId, Map<String, Object> context) {
        this(toolName, arguments, toolCallId, context, null);
    }

    public ToolCallRequest(String toolName, String arguments, String toolCallId, Map<String, Object> context,
            ToolCallExecutionContext executionContext) {
        this.toolName = toolName;
        this.arguments = arguments;
        this.toolCallId = toolCallId;
        this.context = new HashMap<>(context);
        this.executionContext = executionContext;
    }

    public static Builder builder() {
        return new Builder();
    }

    public static Builder builder(ToolCallRequest request) {
        return new Builder().toolName(request.toolName).arguments(request.arguments)
                .toolCallId(request.toolCallId).context(request.context).executionContext(request.executionContext);
    }

    public static ToolCallRequest from(AssistantMessage.ToolCall toolCall) {
        return builder().toolCall(toolCall).build();
    }

    public String getToolName() {
        return toolName;
    }

    public String getArguments() {
        return arguments;
    }

    public String getToolCallId() {
        return toolCallId;
    }

    public Map<String, Object> getContext() {
        return context;
    }

    public Optional<ToolCallExecutionContext> getExecutionContext() {
        return Optional.ofNullable(executionContext);
    }

    public static class Builder {
        private String toolName;
        private String arguments;
        private String toolCallId;
        private Map<String, Object> context = Map.of();
        private ToolCallExecutionContext executionContext;

        public Builder toolCall(AssistantMessage.ToolCall toolCall) {
            toolName = toolCall.name();
            arguments = toolCall.arguments();
            toolCallId = toolCall.id();
            return this;
        }

        public Builder toolName(String toolName) {
            this.toolName = toolName;
            return this;
        }

        public Builder arguments(String arguments) {
            this.arguments = arguments;
            return this;
        }

        public Builder toolCallId(String toolCallId) {
            this.toolCallId = toolCallId;
            return this;
        }

        public Builder context(Map<String, Object> context) {
            this.context = context;
            return this;
        }

        public Builder executionContext(ToolCallExecutionContext executionContext) {
            this.executionContext = executionContext;
            return this;
        }

        public ToolCallRequest build() {
            return new ToolCallRequest(toolName, arguments, toolCallId, context, executionContext);
        }
    }
}
