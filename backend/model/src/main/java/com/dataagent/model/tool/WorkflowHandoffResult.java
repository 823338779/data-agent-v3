package com.dataagent.model.tool;

/** 将当前批次移交给指定工作流的控制结果。 */
public record WorkflowHandoffResult(String workflowName, String confirmedRequest) implements ToolExecutionResult {

}
