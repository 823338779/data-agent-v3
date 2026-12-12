package com.dataagent.runtime.workflow;

import com.dataagent.runtime.agent.ReactAgent;
import java.util.function.Supplier;

/** 工作流定义可作为 Spring 单例；启动时构建供各 Run 共用的节点和边。 */
public abstract class AbstractWorkflowDefinition {
    /** 工作流的唯一注册名称。 */
    private final String workflowName;
    /** 工作流定义版本号，用于确保恢复旧快照时始终路由到原版本图。 */
    private final int definitionVersion;
    /** 供模型路由决策参考的工作流用途说明。 */
    private final String description;

    /** 由子类传入工作流名称、版本号和用途描述。 */
    protected AbstractWorkflowDefinition(String workflowName, int definitionVersion, String description) {
        this.workflowName = workflowName;
        this.definitionVersion = definitionVersion;
        this.description = description;
    }

    /** 返回工作流唯一注册名称。 */
    public final String workflowName() {
        return workflowName;
    }

    /** 返回供模型路由决策参考的工作流用途说明。 */
    public final String description() {
        return description;
    }

    /** 构建并装配完整的工作流图对象，供驱动器在所有 Run 间复用。 */
    public final WorkflowGraph build(Supplier<ReactAgent.Builder> agentBuilderFactory) {
        WorkflowGraph graph = new WorkflowGraph(workflowName, definitionVersion, description);
        configure(graph, agentBuilderFactory);
        return graph;
    }

    /** 由具体工作流子类实现，向图中注册全部节点与有向边。 */
    protected abstract void configure(WorkflowGraph graph, Supplier<ReactAgent.Builder> agentBuilderFactory);
}
