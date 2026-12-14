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

    /**
     * 执行快照当前所在的节点：
     * - 节点正常完成：根据出边计算下一跳，返回指向下一个节点（或 END）的新快照；
     * - 节点中途暂停：捕获 WorkflowPausedException，返回仍停留在当前节点、携带待答问题的等待快照。
     */
    WorkflowSnapshot step(WorkflowSnapshot snapshot, RunExecution runExecution) {
        WorkflowNodeContext context = new WorkflowNodeContext(snapshot, runExecution);
        try {
            nodes.get(snapshot.nodeId()).accept(context);
        } catch (WorkflowPausedException waiting) {
            // 节点内通过 askHuman 或子 Agent 的 ask_user 暂停：不计算下一跳，保留当前节点与待答状态。
            return context.snapshot();
        }
        // 当前节点执行完成：按边/条件边算出下一个节点 ID；返工即使回到同名节点，也要分配新的访问 ID。
        String next = next(snapshot.nodeId(), context);
        return snapshot.nextNode(next, context.businessData());
    }

    private String next(String id, WorkflowNodeContext context) {
        String next = edges.get(id).apply(context);
        if (!END.equals(next) && !nodes.containsKey(next)) throw new IllegalStateException("节点没有可用的出边：" + id);
        return next;
    }
}
