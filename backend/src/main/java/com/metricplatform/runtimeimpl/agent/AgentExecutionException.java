package com.metricplatform.runtimeimpl.agent;

/**
 * Agent 未取得最终回答时的异常，保留停止时的执行状态与原始原因。
 */
final class AgentExecutionException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final AgentExecutionResult result;

    AgentExecutionException(String message, AgentExecutionResult result, Throwable cause) {
        super(message, cause);
        this.result = result;
    }

    AgentExecutionResult getResult() {
        return this.result;
    }
}
