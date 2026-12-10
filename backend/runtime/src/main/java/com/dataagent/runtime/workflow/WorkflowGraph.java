package com.dataagent.runtime.workflow;

import com.dataagent.model.workflow.WorkflowSnapshot;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;
import org.springframework.util.Assert;

/** 普通节点只更新业务数据，图用注册的边决定下一个访问。 */
public final class WorkflowGraph {
    public static final String START = "__START__";
    public static final String END = "__END__";

    private final String workflowName;
    private final int definitionVersion;
    private final String description;
    private final Map<String, Consumer<WorkflowNodeContext>> nodeActionsById = new HashMap<>();
    private final Map<String, Function<WorkflowNodeContext, String>> nextNodeResolversById = new HashMap<>();

    public WorkflowGraph(String workflowName, int definitionVersion, String description) {
        Assert.hasText(description, "工作流用途不能为空");
        this.workflowName = workflowName;
        this.definitionVersion = definitionVersion;
        this.description = description;
    }
    public String workflowName() { return workflowName; }
    public int definitionVersion() { return definitionVersion; }
    public String description() { return description; }

    public void addNode(String id, Consumer<WorkflowNodeContext> node) {
        nodeActionsById.put(id, node);
    }

    public void addEdge(String from, String to) {
        nextNodeResolversById.put(from, nodeContext -> to);
    }

    public void addConditionEdge(String from, Function<WorkflowNodeContext, String> nextNode) {
        nextNodeResolversById.put(from, nextNode);
    }

    public WorkflowSnapshot start(Map<String, Object> data) {
        return WorkflowSnapshot.start(workflowName, definitionVersion, next(START, null), data);
    }

    void visit(String id, WorkflowNodeContext nodeContext) {
        nodeActionsById.get(id).accept(nodeContext);
    }

    String next(String id, WorkflowNodeContext nodeContext) {
        String next = nextNodeResolversById.get(id).apply(nodeContext);
        if (!END.equals(next) && !nodeActionsById.containsKey(next)) throw new IllegalStateException("节点没有可用的出边：" + id);
        return next;
    }
}
