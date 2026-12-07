package com.dataagent.tool.workflow;

import java.util.List;

/** 工具已产生问题，等待用户提供这次调用的结果。 */
public final class UserInputRequired extends RuntimeException {
    private final List<String> options;

    public UserInputRequired(String question, List<String> options) {
        super(question, null, false, false);
        this.options = List.copyOf(options);
    }

    public String question() { return getMessage(); }
    public List<String> options() { return options; }
}
