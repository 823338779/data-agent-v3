package com.dataagent.runtime.agent;

import com.dataagent.tool.AbstractTool;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.definition.ToolDefinition;

public final class NamedStubToolCallback extends AbstractTool<String, String> {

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
    protected String parse(String input) {
        return input;
    }

    @Override
    public String execute(String input, ToolContext context) {
        return "ok";
    }

    @Override
    protected String serialize(String response) {
        return response;
    }
}
