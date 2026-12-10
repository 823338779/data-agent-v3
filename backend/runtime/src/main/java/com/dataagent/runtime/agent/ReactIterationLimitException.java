package com.dataagent.runtime.agent;

/** 子执行耗尽本次访问的预算，由持有聊天 Run 的调用方写入终态。 */
public final class ReactIterationLimitException extends RuntimeException {
    static final String ITERATION_LIMIT_MESSAGE = "已达到最大执行轮次，未生成最终回答。";
    private final int modelIterationCount;

    ReactIterationLimitException(int modelIterationCount) {
        super(ITERATION_LIMIT_MESSAGE);
        this.modelIterationCount = modelIterationCount;
    }

    public int modelIterationCount() { return modelIterationCount; }
}
