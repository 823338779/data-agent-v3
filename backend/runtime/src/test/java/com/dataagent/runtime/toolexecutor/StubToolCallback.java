package com.dataagent.runtime.toolexecutor;

import java.util.Map;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

final class StubToolCallback implements ToolCallback {
    private final ToolDefinition definition;
    private final ToolHandler handler;

    StubToolCallback(ToolDefinition definition, ToolHandler handler) {
        this.definition = definition;
        this.handler = handler;
    }

    @Override
    public ToolDefinition getToolDefinition() { return definition; }

    @Override
    public String call(String toolInput) { return handler.handle(toolInput, new ToolContext(Map.of())); }

    @Override
    public String call(String toolInput, ToolContext toolContext) {
        return handler.handle(toolInput, toolContext);
    }
}
