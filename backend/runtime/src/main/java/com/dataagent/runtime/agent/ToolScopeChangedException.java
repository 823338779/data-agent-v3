package com.dataagent.runtime.agent;

/** 待答批次无法在原工具范围内继续，尚未执行任何剩余工具。 */
public final class ToolScopeChangedException extends IllegalStateException {
    public ToolScopeChangedException(String reason) {
        super(reason + "，请新建会话重新发起需求。");
    }
}
