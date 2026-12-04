package com.metricplatform.runtimeimpl.agent;

/**
 * 一次 Agent 执行的停止状态。
 */
public enum AgentStatusEnum {

    /** 模型已给出不含工具调用的最终回答。 */
    COMPLETED,

    /** 已达到本次执行允许的最大模型调用次数。 */
    ITERATION_LIMIT,

    /** 模型调用失败或响应不符合工具调用协议。 */
    FAILED,

    /** 调用方已取消本次流式请求。 */
    CANCELLED
}
