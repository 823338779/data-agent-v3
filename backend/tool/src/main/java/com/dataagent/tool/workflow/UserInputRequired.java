package com.dataagent.tool.workflow;

import java.util.List;

/** 工具已产生问题，等待用户提供这次调用的结果。 */
public final class UserInputRequired extends RuntimeException {
    private final List<String> options;
    private final boolean workflowInvitation;

    public UserInputRequired(String question, List<String> options) {
        this(question, options, false);
    }

    public UserInputRequired(String question, List<String> options, boolean workflowInvitation) {
        super(question, null, false, false);
        this.options = List.copyOf(options);
        this.workflowInvitation = workflowInvitation;
    }

    public boolean isWorkflowInvitation() { return workflowInvitation; }
    public String question() { return getMessage(); }
    public List<String> options() { return options; }
}
