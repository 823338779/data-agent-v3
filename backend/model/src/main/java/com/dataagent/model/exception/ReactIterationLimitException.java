package com.dataagent.model.exception;

/** 聊天或工作流节点已耗尽本次访问的模型轮次。 */
public final class ReactIterationLimitException extends RuntimeException {
    public ReactIterationLimitException() {
        super("已达到最大执行轮次，未生成最终回答。");
    }
}
