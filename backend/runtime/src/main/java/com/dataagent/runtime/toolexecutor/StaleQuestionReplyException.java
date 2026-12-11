package com.dataagent.runtime.toolexecutor;

/** 用户回复的问题 ID 与当前会话待答问题不一致时抛出。 */
public class StaleQuestionReplyException extends RuntimeException {
    /** 使用固定中文业务提示构造过期答复异常。 */
    public StaleQuestionReplyException() {
        super("待答问题已变化，请刷新会话后再回复。");
    }
}
