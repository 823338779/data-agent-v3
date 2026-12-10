package com.dataagent.runtime.workflow;

import java.util.function.Supplier;

import com.dataagent.runtime.agent.ReactAgent;

/** 工作流定义可作为 Spring 单例；启动时构建供各 Run 共用的节点和边。 */
public abstract class AbstractWorkflowDefinition {
    private final String workflowName;
    private final int definitionVersion;
    private final String description;

    protected AbstractWorkflowDefinition(String workflowName, int definitionVersion, String description) {
        this.workflowName = workflowName;
        this.definitionVersion = definitionVersion;
        this.description = description;
    }

    public final WorkflowGraph build(Supplier<ReactAgent.Builder> agentBuilderFactory) {
        WorkflowGraph graph = new WorkflowGraph(workflowName, definitionVersion, description);
        configure(graph, agentBuilderFactory);
        return graph;
    }

    protected abstract void configure(WorkflowGraph graph, Supplier<ReactAgent.Builder> agentBuilderFactory);
}
