package com.dataagent.model.tool;

/** 工具执行后要求中止当前批次及后续工具调用的通用控制信号。 */
public record BatchStopSignal(String stopCode, String skipReason, boolean disableRootTools) {
}
