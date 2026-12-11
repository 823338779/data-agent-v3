package com.dataagent.runtime.workflow;

import com.dataagent.model.workflow.WorkflowSnapshot;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;
import org.springframework.util.Assert;

/** 普通节点只更新业务数据，图用注册的边决定下一个访问。 */
public final class WorkflowGraph {
    /** 虚拟起始节点标识，用于通过出边定位第一个真实业务节点。 */
    public static final String START = "__START__";
    /** 虚拟结束节点标识，到达该节点表示整个工作流执行完毕。 */
    public static final String END = "__END__";

    /** 工作流名称。 */
    private final String workflowName;
    /** 工作流定义版本号。 */
    private final int definitionVersion;
    /** 工作流用途说明。 */
    private final String description;
    /** 节点 ID 到节点执行逻辑的映射表。 */
    private final Map<String, Consumer<WorkflowNodeContext>> nodeActionsById = new HashMap<>();
    /** 节点 ID 到下一跳节点路由函数的映射表。 */
    private final Map<String, Function<WorkflowNodeContext, String>> nextNodeResolversById = new HashMap<>();

    /** 创建工作流图并校验用途描述非空。 */
    public WorkflowGraph(String workflowName, int definitionVersion, String description) {
        Assert.hasText(description, "工作流用途不能为空");
        this.workflowName = workflowName;
        this.definitionVersion = definitionVersion;
        this.description = description;
    }
    /** 返回工作流名称。 */
    public String workflowName() { return workflowName; }
    /** 返回工作流版本号。 */
    public int definitionVersion() { return definitionVersion; }
    /** 返回工作流用途描述。 */
    public String description() { return description; }

    /** 注册一个可执行节点及其处理动作。 */
    public void addNode(String id, Consumer<WorkflowNodeContext> node) {
        nodeActionsById.put(id, node);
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

    /** 执行指定节点 ID 对应的业务动作。 */
    void visit(String id, WorkflowNodeContext nodeContext) {
        nodeActionsById.get(id).accept(nodeContext);
    }

    /** 解析指定节点的下一跳目标，并校验其为 END 或已注册的合法节点。 */
    String next(String id, WorkflowNodeContext nodeContext) {
        String next = nextNodeResolversById.get(id).apply(nodeContext);
        if (!END.equals(next) && !nodeActionsById.containsKey(next)) throw new IllegalStateException("节点没有可用的出边：" + id);
        return next;
    }
}
