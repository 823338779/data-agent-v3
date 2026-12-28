package com.dataagent.runtime.workflow;

import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.runtime.agent.RunExecution;
import com.dataagent.runtime.helper.ConversationTranscript;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 一次工作流节点访问的执行上下文，隔离业务数据、工具上下文和节点停止状态。 */
public final class WorkflowNodeContext {
    private static final Pattern FIELD = Pattern.compile("(?<!\\{)\\{([a-zA-Z_][a-zA-Z0-9_]*)\\}(?!\\})");

    private final RunExecution runExecution;
    private final WorkflowSnapshot snapshot;
    private String stopCode;

    WorkflowNodeContext(WorkflowSnapshot snapshot, RunExecution runExecution) {
        this.runExecution = runExecution;
        this.snapshot = snapshot.withNodeState(ConversationTranscript.copyState(snapshot.nodeState()));
    }

    public Map<String, Object> businessData() {
        return snapshot.businessData();
    }

    public PendingQuestion pendingQuestion() {
        return snapshot.pendingQuestion();
    }

    public Map<String, Object> toolContext() {
        return runExecution.context().toolContext();
    }

    public String stopCode() {
        return stopCode;
    }

    public boolean isStopped() {
        return stopCode != null;
    }

    void markStopped(String code) {
        this.stopCode = code;
    }

    String renderInstruction(String template) {
        Matcher matcher = FIELD.matcher(template);
        StringBuilder rendered = new StringBuilder();
        while (matcher.find()) {
            String fieldValue = Objects.toString(businessData().get(matcher.group(1)), "");
            matcher.appendReplacement(rendered, Matcher.quoteReplacement(fieldValue));
        }
        matcher.appendTail(rendered);
        return rendered.toString();
    }

    WorkflowSnapshot snapshot() {
        return snapshot;
    }
}
