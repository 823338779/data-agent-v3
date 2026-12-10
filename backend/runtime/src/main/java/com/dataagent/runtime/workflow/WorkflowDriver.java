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
            Function<ReactAgent, WorkflowNodeContext.ReactNodeRunner> reactRunnerFactory) {
        // 恢复使用快照记录的定义及版本，不静默切换到其他版本的图。
        WorkflowGraph graph = definitions.stream()
                .filter(candidate -> candidate.workflowName().equals(snapshot.workflowName()) && candidate.definitionVersion() == snapshot.definitionVersion())
                .findFirst().orElseThrow(() -> new IllegalStateException("工作流定义版本不可用：" + snapshot.workflowName() + "@" + snapshot.definitionVersion()));
        WorkflowNodeContext nodeContext = new WorkflowNodeContext(snapshot, toolContext, reactRunnerFactory);
        try {
            // 按快照中的节点恢复；驱动器不需要知道该节点因哪个业务动作停下。
            graph.visit(snapshot.nodeId(), nodeContext);
        } catch (WorkflowNodeContext.WorkflowPausedException waiting) {
            // 暂停时返回同一节点、同一次访问的快照，不计算下一条边。
            return nodeContext.waiting();
        }
        String nextNodeId = graph.next(snapshot.nodeId(), nodeContext);
        // 正常完成才前往下一节点；即使回到同名节点，也开启一次新的访问。
        return WorkflowSnapshot.start(graph.workflowName(), graph.definitionVersion(), nextNodeId, nodeContext.businessData());
    }
}
