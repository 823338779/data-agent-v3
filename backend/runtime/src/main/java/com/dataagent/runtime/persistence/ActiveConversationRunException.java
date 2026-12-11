package com.dataagent.runtime.persistence;

/** 会话已有活动运行，此时提交新提问或删除会话会触发此异常。 */
public final class ActiveConversationRunException extends RuntimeException {
    /** 使用固定中文业务提示构造并发冲突异常。 */
    public ActiveConversationRunException() {
        super("该会话正在运行，请等本轮结束。");
    }
}
