package com.dataagent.model.tool;

/** 工具批次执行后的显式控制流结果，替代异常驱动的控制信号。 */
public sealed interface ToolBatchOutcome permits CompletedToolBatch, AwaitingUserInputToolBatch, WorkflowHandoffToolBatch {

}
