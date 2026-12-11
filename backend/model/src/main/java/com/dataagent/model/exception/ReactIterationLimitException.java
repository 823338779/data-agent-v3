package com.dataagent.model.exception;

import lombok.Getter;
import lombok.experimental.Accessors;

/** 子执行耗尽本次访问的预算，由持有聊天 Run 的调用方写入终态。 */
@Getter
@Accessors(fluent = true)
public final class ReactIterationLimitException extends RuntimeException {
    /** 达到最大迭代轮次时统一对外展示和落库的提示文案。 */
    public static final String ITERATION_LIMIT_MESSAGE = "已达到最大执行轮次，未生成最终回答。";
    /** 触发上限时本次子执行已经消耗的模型调用轮次。 */
    private final int modelIterationCount;

    /** 构造迭代上限异常并记录当前已执行的模型轮次。 */
    public ReactIterationLimitException(int modelIterationCount) {
        super(ITERATION_LIMIT_MESSAGE);
        this.modelIterationCount = modelIterationCount;
    }
}
