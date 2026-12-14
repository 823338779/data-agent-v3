package com.dataagent.model.tool;

/** 工具层返回的已校验工作流启动请求，由运行时在当前工具批次内驱动执行。 */
public record StartWorkflowResult(String workflowName, String confirmedRequest) implements ToolExecutionResult {
}
