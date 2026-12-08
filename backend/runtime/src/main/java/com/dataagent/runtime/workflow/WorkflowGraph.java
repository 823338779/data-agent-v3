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

    private final String name;
    private final int version;
    private final String description;
    private final Map<String, Consumer<NodeContext>> nodes = new HashMap<>();
    private final Map<String, Function<NodeContext, String>> edges = new HashMap<>();

    public WorkflowGraph(String name, int version, String description) {
        Assert.hasText(description, "工作流用途不能为空");
        this.name = name;
        this.version = version;
        this.description = description;
    }
    public String name() { return name; }
    public int version() { return version; }
    public String description() { return description; }

    public void addNode(String id, Consumer<NodeContext> node) {
        nodes.put(id, node);
    }

    public void addEdge(String from, String to) {
        edges.put(from, ctx -> to);
    }

    public void addConditionEdge(String from, Function<NodeContext, String> nextNode) {
        edges.put(from, nextNode);
    }

    public WorkflowSnapshot start(Map<String, Object> data) {
        return WorkflowSnapshot.start(name, version, next(START, null), data);
    }

    void visit(String id, NodeContext ctx) {
        nodes.get(id).accept(ctx);
    }

    String next(String id, NodeContext ctx) {
        String next = edges.get(id).apply(ctx);
        if (!END.equals(next) && !nodes.containsKey(next)) throw new IllegalStateException("节点没有可用的出边：" + id);
        return next;
    }
}
