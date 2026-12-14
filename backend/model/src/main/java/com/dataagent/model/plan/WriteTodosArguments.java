package com.dataagent.model.plan;

import java.util.List;
import org.springframework.ai.tool.annotation.ToolParam;

public record WriteTodosArguments(@ToolParam(required = false) String planId,
        @ToolParam(required = false) String goal, List<PlanTodo> todos) {
    public WriteTodosArguments {
        todos = List.copyOf(todos);
    }
}
