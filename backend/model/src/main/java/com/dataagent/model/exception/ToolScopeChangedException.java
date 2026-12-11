package com.dataagent.model.exception;

/** 待答批次无法在原工具范围内继续，尚未执行任何剩余工具。 */
public final class ToolScopeChangedException extends IllegalStateException {
    /** 构造工具范围变更异常，并附上引导用户新建会话的提示。 */
    public ToolScopeChangedException(String reason) {
        super(reason + "，请新建会话重新发起需求。");
    }
}
