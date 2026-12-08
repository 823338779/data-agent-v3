package com.dataagent.runtime.workflow;

import java.util.function.Supplier;

import com.dataagent.runtime.agent.ReactAgent;

/** 工作流定义可作为 Spring 单例；启动时构建供各 Run 共用的节点和边。 */
public abstract class AbstractWorkflowGraph {
    private final String name;
    private final int version;
    private final String description;

    protected AbstractWorkflowGraph(String name, int version, String description) {
        this.name = name;
        this.version = version;
        this.description = description;
    }

    public final WorkflowGraph build(Supplier<ReactAgent.Builder> agents) {
        WorkflowGraph graph = new WorkflowGraph(name, version, description);
        configure(graph, agents);
        return graph;
    }

    protected abstract void configure(WorkflowGraph graph, Supplier<ReactAgent.Builder> agents);
}
