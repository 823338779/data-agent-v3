package com.metricplatform.runtimeimpl.workflow;

public class StaleWorkflowFeedbackException extends RuntimeException {
    public StaleWorkflowFeedbackException() {
        super("待答问题已变化，请刷新会话后再回复。");
    }
}
