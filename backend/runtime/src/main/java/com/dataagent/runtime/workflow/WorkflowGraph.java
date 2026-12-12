package com.dataagent.runtime.workflow;

import com.dataagent.model.exception.WorkflowPausedException;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.runtime.agent.RunExecution;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.experimental.Accessors;

/** 每次只推进一个节点，调用方持久化结果后才能继续。 */
@RequiredArgsConstructor
@Accessors(fluent = true)
public final class WorkflowGraph {
    public static final String START = "__START__";
    public static final String END = "__END__";

    @Getter private final String workflowName;
    @Getter private final int definitionVersion;
    private final Map<String, Consumer<WorkflowNodeContext>> nodes = new HashMap<>();
    private final Map<String, Function<WorkflowNodeContext, String>> edges = new HashMap<>();

    public void addNode(String id, Consumer<WorkflowNodeContext> action) {
        nodes.put(id, action);
    }

    public void addEdge(String from, String to) {
        edges.put(from, context -> to);
    }

    public void addConditionEdge(String from, Function<WorkflowNodeContext, String> next) {
        edges.put(from, next);
    }

    WorkflowSnapshot start(Map<String, Object> data) {
        return WorkflowSnapshot.start(workflowName, definitionVersion, next(START, null), data);
    }

    WorkflowSnapshot step(WorkflowSnapshot snapshot, RunExecution run) {
        WorkflowNodeContext context = new WorkflowNodeContext(snapshot, run);
        try {
            nodes.get(snapshot.nodeId()).accept(context);
        } catch (WorkflowPausedException waiting) {
            return context.waiting();
        }
        // 返工即使回到同名节点，也要分配新的访问 ID。
        String next = next(snapshot.nodeId(), context);
        return WorkflowSnapshot.start(workflowName, definitionVersion, next, context.businessData());
    }

    private String next(String id, WorkflowNodeContext context) {
        String next = edges.get(id).apply(context);
        if (!END.equals(next) && !nodes.containsKey(next)) throw new IllegalStateException("节点没有可用的出边：" + id);
        return next;
    }
}
