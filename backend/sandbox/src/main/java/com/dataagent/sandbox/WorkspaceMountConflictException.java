package com.dataagent.sandbox;

/** 同一会话工作区已有活动挂载或待恢复锁时抛出的冲突异常。 */
public class WorkspaceMountConflictException extends IllegalStateException {
    public WorkspaceMountConflictException(String message) {
        super(message);
    }
}
