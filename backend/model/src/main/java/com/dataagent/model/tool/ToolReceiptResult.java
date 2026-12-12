package com.dataagent.model.tool;

import org.springframework.ai.chat.messages.part.ToolResultPart;

/** 普通工具回执结果，提交后继续执行批次内后续工具。 */
public record ToolReceiptResult(ToolResultPart receipt) implements ToolExecutionResult {

}
