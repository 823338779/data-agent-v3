package com.dataagent.runtime.workflow;

import com.dataagent.model.agent.RunContext;
import com.dataagent.model.chat.UserAnswer;
import com.dataagent.model.tool.StartWorkflowResult;
import com.dataagent.model.workflow.WorkflowExecutionResult;
import com.dataagent.model.workflow.WorkflowNodeProgress;
import com.dataagent.model.workflow.WorkflowNodeStatus;
import com.dataagent.model.workflow.WorkflowPauseCommit;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.runtime.agent.RunExecution;
import com.dataagent.runtime.persistence.ConversationStore;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;

/** 负责工作流实例的启动、恢复与逐节点推进，暂停快照直接通过 WorkflowExecutionResult 返回给顶层运行时提交。 */
@RequiredArgsConstructor
public final class WorkflowRunner {
    private final ConversationStore store;
    private final List<WorkflowGraph> graphs;

    /** 启动一个新的工作流实例并推进到暂停点或终点。 */
    public WorkflowExecutionResult start(RunExecution runExecution, StartWorkflowResult start, String userInput) {
        RunContext context = runExecution.context();
        WorkflowGraph graph = graphs.stream()
                .filter(candidate -> candidate.workflowName().equals(start.workflowName()))
                .reduce((previous, latest) -> latest)
                .orElseThrow(() -> new IllegalStateException("请选择当前运行已注册的工作流"));
        String request = userInput + "\n已确认的对话上下文：" + start.confirmedRequest();
        WorkflowSnapshot snapshot = graph.start(Map.of("request", request));
        store.startWorkflow(context.identity(), context.sessionId(), context.runId(), snapshot);
        return drive(runExecution, snapshot, null);
    }

    /** 恢复本 Run 已领取的工作流实例并推进到下一个暂停点或终点。 */
    public WorkflowExecutionResult resume(RunExecution runExecution, WorkflowSnapshot claimed, UserAnswer answer) {
        return drive(runExecution, claimed, answer);
    }

    private WorkflowExecutionResult drive(RunExecution runExecution, WorkflowSnapshot startSnapshot, UserAnswer initialAnswer) {
        RunContext context = runExecution.context();
        WorkflowSnapshot current = startSnapshot;
        UserAnswer pendingAnswer = initialAnswer;
        runExecution.events().workflowNode(current.progress(WorkflowNodeStatus.RUNNING, null));
        WorkflowGraph graph = graphs.stream()
                .filter(candidate -> candidate.workflowName().equals(current.workflowName())
                        && candidate.definitionVersion() == current.definitionVersion())
                .findFirst().orElseThrow(() -> new IllegalStateException("工作流定义版本不可用："
                        + current.workflowName() + "@" + current.definitionVersion()));
        while (true) {
            UserAnswer consumedAnswer = pendingAnswer;
            pendingAnswer = null;
            WorkflowSnapshot next = graph.step(current, consumedAnswer, runExecution);
            if (next.pendingQuestion() != null) {
                return WorkflowExecutionResult.paused(new WorkflowPauseCommit(current, next));
            }
            WorkflowNodeProgress completed = graph.completedNode(current, next, consumedAnswer,
                    runExecution.progress().batchStopSignal() != null);
            if (WorkflowGraph.END.equals(next.nodeId())) {
                store.completeWorkflow(context.identity(), context.runId(), current, next, completed);
                runExecution.events().workflowNode(completed);
                return WorkflowExecutionResult.completed((String) next.variables().get("result"));
            }
            WorkflowSnapshot saved = store.advanceWorkflow(context.identity(), context.runId(), current, next, completed);
            runExecution.events().workflowNode(completed);
            runExecution.events().workflowNode(saved.progress(WorkflowNodeStatus.RUNNING, null));
            current = saved;
        }
    }
}
