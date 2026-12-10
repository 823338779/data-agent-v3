package com.dataagent.tool.chat;

/** 回调将执行权交回运行时；不是工具错误。 */
public abstract class ToolControlSignal extends RuntimeException {
    protected ToolControlSignal(String message) {
        super(message, null, false, false);
    }
}
