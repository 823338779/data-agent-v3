package com.dataagent.model.tool;

import org.springframework.ai.chat.messages.part.ToolResultPart;

/** 工具已产生回执，但同时要求中止本批次剩余调用并向上传递停止码。 */
public record StopBatchResult(ToolResultPart receipt, BatchStopSignal signal) implements ToolExecutionResult {
}
