package com.dataagent.model.tool;

/** 单次工具调用的统一执行结果，涵盖普通回执与批次控制流信号。 */
public sealed interface ToolExecutionResult permits ToolReceiptResult, AwaitUserInputResult, StartWorkflowResult, UpdatePlanResult {

}
