package com.dataagent.runtime.workflow;

import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.runtime.agent.ReactAgent;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/** 一次推进对应一个可原子保存的节点边界；调用方提交后再执行下一次。 */
public final class WorkflowDriver {
    private final List<WorkflowGraph> definitions;

    public WorkflowDriver(WorkflowGraph... definitions) {
        this.definitions = List.of(definitions);
    }

    public WorkflowSnapshot step(WorkflowSnapshot snapshot, Map<String, Object> toolContext,
            Function<ReactAgent, NodeContext.ReactRunner> runners) {
        WorkflowGraph graph = definitions.stream()
                .filter(candidate -> candidate.name().equals(snapshot.definition()) && candidate.version() == snapshot.definitionVersion())
                .findFirst().orElseThrow(() -> new IllegalStateException("工作流定义版本不可用：" + snapshot.definition() + "@" + snapshot.definitionVersion()));
        NodeContext context = new NodeContext(snapshot, toolContext, runners);
        try {
            graph.visit(snapshot.node(), context);
        } catch (NodeContext.Paused waiting) {
            return context.waiting();
        }
        String nextNodeId = graph.next(snapshot.node(), context);
        return WorkflowSnapshot.start(graph.name(), graph.version(), nextNodeId, context.data());
    }
}
