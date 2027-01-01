package com.dataagent.sandbox;

/** 无法确认 Python 执行容器已停止时抛出，调用方不得继续卸载工作区。 */
public class SandboxRunnerNotStoppedException extends IllegalStateException {
    public SandboxRunnerNotStoppedException(String message) {
        super(message);
    }

    public SandboxRunnerNotStoppedException(String message, Throwable cause) {
        super(message, cause);
    }
}
