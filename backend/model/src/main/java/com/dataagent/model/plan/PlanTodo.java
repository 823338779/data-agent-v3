package com.dataagent.model.plan;

import org.springframework.ai.tool.annotation.ToolParam;

public record PlanTodo(String id, String title, TodoStatus status, @ToolParam(required = false) String note) {}
