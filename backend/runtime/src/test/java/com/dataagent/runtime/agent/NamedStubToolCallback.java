package com.dataagent.runtime.agent;

import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

public final class NamedStubToolCallback implements ToolCallback {

    private final ToolDefinition definition;

    public NamedStubToolCallback(String name) {
        this.definition = ToolDefinition.builder()
                .name(name)
                .description("stub " + name)
                .inputSchema("{\"type\":\"object\",\"properties\":{}}")
                .build();
    }

    @Override
    public ToolDefinition getToolDefinition() {
        return definition;
    }

    @Override
    public String call(String toolInput) {
        return "ok";
    }

    @Override
    public String call(String toolInput, ToolContext toolContext) {
        return "ok";
    }
}
