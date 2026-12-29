package com.dataagent.runtime.workflow;

import com.dataagent.model.agent.RunContext;
import com.dataagent.model.tool.StartWorkflowResult;
import com.dataagent.model.workflow.WorkflowExecutionResult;
import com.dataagent.model.workflow.WorkflowNodeProgress;
import com.dataagent.model.workflow.WorkflowNodeStatus;
import com.dataagent.model.workflow.WorkflowPauseCommit;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.runtime.agent.RunExecution;
import com.dataagent.runtime.agent.RunWorkflowTrack;
import com.dataagent.runtime.persistence.ConversationStore;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;

/** 负责工作流实例的启动、恢复与逐节点推进，暂停变更随主对话终态同一事务提交。 */
@RequiredArgsConstructor
public final class WorkflowRunner {
    private final ConversationStore store;
    private final List<WorkflowGraph> graphs;

    /** 启动一个新的工作流实例并推进到暂停点或终点。 */
    public WorkflowExecutionResult start(RunExecution runExecution, StartWorkflowResult start, String userInput) {
        RunContext context = runExecution.context();
        RunWorkflowTrack workflowTrack = runExecution.workflow();
        WorkflowGraph graph = graphs.stream()
                .filter(candidate -> candidate.workflowName().equals(start.workflowName()))
                .reduce((previous, current) -> current)
                .orElseThrow(() -> new IllegalStateException("请选择当前运行已注册的工作流"));
        String request = userInput + "\n已确认的对话上下文：" + start.confirmedRequest();
        WorkflowSnapshot initial = graph.start(Map.of("request", request));
        WorkflowSnapshot current = store.startWorkflow(context.identity(), context.sessionId(), context.runId(), initial);
        workflowTrack.enter(current);
        try {
            return drive(runExecution);
        } finally {
            workflowTrack.exit();
        }
    }

    /** 恢复本 Run 已领取的工作流实例并推进到下一个暂停点或终点。 */
    public WorkflowExecutionResult resume(RunExecution runExecution, String workflowInstanceId) {
        RunWorkflowTrack workflowTrack = runExecution.workflow();
        WorkflowSnapshot claimed = workflowTrack.requireClaimedForResume(workflowInstanceId);
        workflowTrack.enter(claimed);
        try {
            return drive(runExecution);
        } finally {
            workflowTrack.exit();
        }
    }

    private WorkflowExecutionResult drive(RunExecution runExecution) {
        RunContext context = runExecution.context();
        RunWorkflowTrack workflowTrack = runExecution.workflow();
        WorkflowSnapshot snapshot = workflowTrack.runningSnapshot();
        runExecution.events().workflowNode(snapshot.progress(WorkflowNodeStatus.RUNNING, null));
        WorkflowGraph graph = graphs.stream()
                .filter(candidate -> candidate.workflowName().equals(snapshot.workflowName())
                        && candidate.definitionVersion() == snapshot.definitionVersion())
                .findFirst().orElseThrow(() -> new IllegalStateException("工作流定义版本不可用："
                        + snapshot.workflowName() + "@" + snapshot.definitionVersion()));
        while (true) {
            WorkflowSnapshot current = workflowTrack.runningSnapshot();
            WorkflowSnapshot next = graph.step(current, runExecution);
            if (next.pendingQuestion() != null) {
                workflowTrack.recordPause(new WorkflowPauseCommit(current, next));
                return WorkflowExecutionResult.paused(next.instanceId(), next.pendingQuestion());
            }
            WorkflowNodeProgress completed = graph.completedNode(current, next, runExecution.progress().batchStopSignal() != null);
            if (WorkflowGraph.END.equals(next.nodeId())) {
                store.completeWorkflow(context.identity(), context.runId(), current, next, completed);
                runExecution.events().workflowNode(completed);
                workflowTrack.clearClaimedForResume();
                return WorkflowExecutionResult.completed((String) next.variables().get("result"));
            }
            WorkflowSnapshot saved = store.advanceWorkflow(context.identity(), context.runId(), current, next, completed);
            runExecution.events().workflowNode(completed);
            runExecution.events().workflowNode(saved.progress(WorkflowNodeStatus.RUNNING, null));
            workflowTrack.clearClaimedForResume();
            workflowTrack.advance(saved);
        }
    }
}
