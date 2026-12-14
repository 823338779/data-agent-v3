package com.dataagent.model.tool;

import com.dataagent.model.plan.WriteTodosArguments;

public record UpdatePlanResult(WriteTodosArguments change) implements ToolExecutionResult {}
