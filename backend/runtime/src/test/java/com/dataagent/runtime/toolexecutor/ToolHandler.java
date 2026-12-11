package com.dataagent.runtime.toolexecutor;

import org.springframework.ai.chat.model.ToolContext;

@FunctionalInterface
interface ToolHandler {
    String handle(String argumentsJson, ToolContext context);
}
