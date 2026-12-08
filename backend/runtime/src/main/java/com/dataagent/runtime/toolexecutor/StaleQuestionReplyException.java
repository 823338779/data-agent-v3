package com.dataagent.runtime.toolexecutor;

public class StaleQuestionReplyException extends RuntimeException {
    public StaleQuestionReplyException() {
        super("待答问题已变化，请刷新会话后再回复。");
    }
}
