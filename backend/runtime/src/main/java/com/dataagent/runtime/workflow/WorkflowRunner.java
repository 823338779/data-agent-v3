package com.dataagent.runtime.workflow;

import com.dataagent.model.agent.AgentLoopState;
import com.dataagent.model.agent.RunContext;
import com.dataagent.model.tool.StartWorkflowResult;
import com.dataagent.model.workflow.WorkflowExecutionResult;
import com.dataagent.model.workflow.WorkflowNodeProgress;
import com.dataagent.model.workflow.WorkflowNodeStatus;
import com.dataagent.model.workflow.WorkflowPauseCommit;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.runtime.agent.RunExecution;
import com.dataagent.runtime.persistence.ConversationStore;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.springframework.util.Assert;

/** 负责工作流实例的启动、恢复与逐节点推进，暂停快照直接通过 WorkflowExecutionResult 返回给顶层运行时提交。 */
public final class WorkflowRunner {
    private final ConversationStore store;
    private final List<WorkflowGraph> graphs;

    public WorkflowRunner(ConversationStore store, List<WorkflowGraph> graphs) {
        Set<String> names = new HashSet<>();
        for (WorkflowGraph graph : graphs) {
            Assert.isTrue(names.add(graph.workflowName()), "工作流名称重复：" + graph.workflowName());
        }
        this.store = store;
        this.graphs = List.copyOf(graphs);
    }

    /** 启动一个新的工作流实例，第一时间将快照 ID 关联到主状态并推进到暂停点或终点。 */
    public WorkflowExecutionResult start(RunExecution runExecution, AgentLoopState chatState, StartWorkflowResult start) {
        long startedNanos = System.nanoTime();
        RunContext context = runExecution.runContext();
        WorkflowGraph graph = graphs.stream()
                .filter(candidate -> candidate.workflowName().equals(start.workflowName()))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("请选择当前运行已注册的工作流"));
        WorkflowSnapshot snapshot = graph.start(Map.of("request", start.confirmedRequest()));
        chatState.bindWorkflowInstanceId(snapshot.instanceId());
        store.startWorkflow(context.identity(), context.sessionId(), context.runId(), snapshot);
        return drive(runExecution, snapshot, null, startedNanos);
    }

    /** 恢复本 Run 已领取的工作流实例并推进到下一个暂停点或终点。 */
    public WorkflowExecutionResult resume(RunExecution runExecution, WorkflowSnapshot claimed, String answerText) {
        return drive(runExecution, claimed, answerText, System.nanoTime());
    }

    private WorkflowExecutionResult drive(RunExecution runExecution, WorkflowSnapshot startSnapshot,
            String initialAnswer, long startedNanos) {
        RunContext context = runExecution.runContext();
        WorkflowSnapshot current = startSnapshot;
        String nextAnswer = initialAnswer;
        runExecution.events().workflowNode(current.progress(WorkflowNodeStatus.RUNNING, null));
        WorkflowGraph graph = graphs.stream()
                .filter(candidate -> candidate.workflowName().equals(startSnapshot.workflowName())
                        && candidate.definitionVersion() == startSnapshot.definitionVersion())
                .findFirst().orElseThrow(() -> new IllegalStateException("工作流定义版本不可用："
                        + startSnapshot.workflowName() + "@" + startSnapshot.definitionVersion()));
        while (true) {
            String consumedAnswer = nextAnswer;
            nextAnswer = null;
            WorkflowSnapshot next = graph.step(current, consumedAnswer, runExecution);
            if (next.pendingQuestion() != null) {
                return WorkflowExecutionResult.paused(new WorkflowPauseCommit(current, next));
            }
            WorkflowNodeProgress completed = graph.completedNode(current, next, consumedAnswer,
                    runExecution.progress().batchStopSignal() != null);
            if (WorkflowGraph.END.equals(next.nodeId())) {
                store.completeWorkflow(context.identity(), context.runId(), current, next, completed);
                runExecution.events().workflowNode(completed);
                long durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);
                return WorkflowExecutionResult.completed((String) next.variables().get("result"), durationMs);
            }
            WorkflowSnapshot saved = store.advanceWorkflow(context.identity(), context.runId(), current, next, completed);
            runExecution.events().workflowNode(completed);
            runExecution.events().workflowNode(saved.progress(WorkflowNodeStatus.RUNNING, null));
            current = saved;
        }
    }
}
