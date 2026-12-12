package com.dataagent.runtime.workflow;

import com.dataagent.runtime.agent.ReactAgent;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.experimental.Accessors;

/** Spring 启动时先用名称和描述注册启动工具，再用聊天 Agent 构建工作流。 */
@RequiredArgsConstructor(access = AccessLevel.PROTECTED)
@Accessors(fluent = true)
public abstract class AbstractWorkflowDefinition {
    @Getter private final String workflowName;
    private final int definitionVersion;
    @Getter private final String description;

    public final WorkflowGraph build(ReactAgent agent) {
        WorkflowGraph graph = new WorkflowGraph(workflowName, definitionVersion);
        configure(graph, agent);
        return graph;
    }

    protected abstract void configure(WorkflowGraph graph, ReactAgent agent);
}
