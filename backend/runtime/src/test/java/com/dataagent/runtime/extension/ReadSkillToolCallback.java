package com.dataagent.runtime.extension;

import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.ai.tool.definition.ToolDefinition;

final class ReadSkillToolCallback implements ToolCallback {
    @Override
    public ToolDefinition getToolDefinition() {
        return DefaultToolDefinition.builder()
                .name("read_skill")
                .description("read skill")
                .inputSchema("{}")
                .build();
    }

    @Override
    public String call(String toolInput) {
        return "";
    }
}
