package com.datagent.tool;

/** 模型可以通过调整工具参数修正的输入错误。 */
public class ToolInputException extends IllegalArgumentException {
    public ToolInputException(String message) { super(message); }
}
