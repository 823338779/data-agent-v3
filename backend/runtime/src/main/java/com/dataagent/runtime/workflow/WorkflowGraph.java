package com.dataagent.runtime.workflow;

import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.runtime.agent.ReactAgent;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;
import lombok.Getter;
import lombok.experimental.Accessors;
import org.springframework.util.Assert;

/** 普通节点只更新业务数据，图用注册的边决定下一个访问。 */
public final class WorkflowGraph {
    /** 虚拟起始节点标识，用于通过出边定位第一个真实业务节点。 */
    public static final String START = "__START__";
    /** 虚拟结束节点标识，到达该节点表示整个工作流执行完毕。 */
    public static final String END = "__END__";

    /** 工作流名称。 */
    @Getter
    @Accessors(fluent = true)
    private final String workflowName;
    /** 工作流定义版本号。 */
    @Getter
    @Accessors(fluent = true)
    private final int definitionVersion;
    /** 工作流用途说明。 */
    @Getter
    @Accessors(fluent = true)
    private final String description;
    /** 节点 ID 到节点定义的映射表。 */
    private final Map<String, WorkflowNode> nodesById = new HashMap<>();
    /** 节点 ID 到下一跳节点路由函数的映射表。 */
    private final Map<String, Function<WorkflowNodeContext, String>> nextNodeResolversById = new HashMap<>();

    /** 创建工作流图并校验用途描述非空。 */
    public WorkflowGraph(String workflowName, int definitionVersion, String description) {
        Assert.hasText(description, "工作流用途不能为空");
        this.workflowName = workflowName;
        this.definitionVersion = definitionVersion;
        this.description = description;
    }

    /** 注册一个普通代码节点。 */
    public void addNode(String id, Consumer<WorkflowNodeContext> action) {
        nodesById.put(id, new WorkflowNode.CodeNode(action));
    }

    /** 注册一个 ReAct Agent 节点。 */
    public void addAgentNode(String id, ReactAgent agent, String outputDataKey) {
        addAgentNode(id, agent, outputDataKey, nodeContext -> {});
    }

    /** 注册一个带完成后处理动作的 ReAct Agent 节点。 */
    public void addAgentNode(String id, ReactAgent agent, String outputDataKey,
            Consumer<WorkflowNodeContext> afterComplete) {
        nodesById.put(id, new WorkflowNode.ReactAgentNode(agent, outputDataKey, afterComplete));
    }

    /** 注册一条无条件有向边，节点完成后固定跳转到目标节点。 */
    public void addEdge(String from, String to) {
        nextNodeResolversById.put(from, nodeContext -> to);
    }

    /** 注册一条条件出边，由节点执行后的上下文动态决定下一个目标节点。 */
    public void addConditionEdge(String from, Function<WorkflowNodeContext, String> nextNode) {
        nextNodeResolversById.put(from, nextNode);
    }

    /** 从 START 的出边解析首个真实节点，生成初始工作流快照。 */
    public WorkflowSnapshot start(Map<String, Object> data) {
        return WorkflowSnapshot.start(workflowName, definitionVersion, next(START, null), data);
    }

    /** 获取指定节点 ID 对应的节点定义。 */
    WorkflowNode node(String id) {
        return nodesById.get(id);
    }

    /** 解析指定节点的下一跳目标，并校验其为 END 或已注册的合法节点。 */
    String next(String id, WorkflowNodeContext nodeContext) {
        String next = nextNodeResolversById.get(id).apply(nodeContext);
        if (!END.equals(next) && !nodesById.containsKey(next)) throw new IllegalStateException("节点没有可用的出边：" + id);
        return next;
    }
}
