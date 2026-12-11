package com.dataagent.model.exception;

public class WorkflowPausedException extends RuntimeException {
    /** 关闭堆栈收集与异常抑制，仅作轻量控制流跳转使用。 */
    public WorkflowPausedException() { super(null, null, false, false); }
}