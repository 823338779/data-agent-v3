package com.dataagent.runtime.workflow;

import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.runtime.helper.ConversationTranscript;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 一次工作流节点访问的执行上下文，隔离共享变量、工具上下文和节点停止状态。 */
public final class WorkflowNodeContext {
    private static final Pattern FIELD = Pattern.compile("(?<!\\{)\\{([a-zA-Z_][a-zA-Z0-9_]*)\\}(?!\\})");

    private final WorkflowSnapshot snapshot;
    private final Map<String, Object> variables;
    private final Map<String, Object> toolContext;
    private String stopCode;

    WorkflowNodeContext(WorkflowSnapshot snapshot, Map<String, Object> toolContext) {
        this.snapshot = snapshot;
        this.variables = ConversationTranscript.copyValues(snapshot.variables());
        this.toolContext = toolContext;
    }

    public Map<String, Object> variables() {
        return variables;
    }

    public PendingQuestion pendingQuestion() {
        return snapshot.pendingQuestion();
    }

    public Map<String, Object> toolContext() {
        return toolContext;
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
            String fieldValue = Objects.toString(variables.get(matcher.group(1)), "");
            matcher.appendReplacement(rendered, Matcher.quoteReplacement(fieldValue));
        }
        matcher.appendTail(rendered);
        return rendered.toString();
    }
}
