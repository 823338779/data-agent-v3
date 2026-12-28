package com.dataagent.runtime.workflow;

import com.dataagent.model.tool.StartWorkflowResult;
import com.dataagent.model.workflow.WorkflowExecutionResult;
import com.dataagent.model.workflow.WorkflowPauseCommit;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.runtime.agent.RunExecution;
import com.dataagent.runtime.agent.RunState;
import com.dataagent.runtime.persistence.ConversationStore;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;

/** 负责工作流实例的启动、恢复与逐节点推进，暂停变更随主对话终态同一事务提交。 */
@RequiredArgsConstructor
public final class WorkflowRunner {
    private final ConversationStore store;
    private final List<WorkflowGraph> graphs;

    /** 启动一个新的工作流实例并推进到暂停点或终点。 */
    public WorkflowExecutionResult start(RunExecution runExecution, StartWorkflowResult start) {
        RunState runState = runExecution.state();
        WorkflowGraph graph = graphs.stream()
                .filter(candidate -> candidate.workflowName().equals(start.workflowName()))
                .reduce((previous, current) -> current)
                .orElseThrow(() -> new IllegalStateException("请选择当前运行已注册的工作流"));
        String userInput = runState.chatState().messages().stream()
                .filter(UserMessage.class::isInstance)
                .reduce((previous, latest) -> latest)
                .map(Message::getText)
                .orElse("");
        String request = userInput + "\n已确认的对话上下文：" + start.confirmedRequest();
        WorkflowSnapshot initial = graph.start(Map.of("request", request));
        WorkflowSnapshot current = store.startWorkflow(runState.identity(), runState.sessionId(), runState.runId(), initial);
        runState.enterWorkflow(current);
        try {
            return drive(runExecution);
        } finally {
            runState.exitWorkflow();
        }
    }

    /** 恢复本 Run 已领取的工作流实例并推进到下一个暂停点或终点。 */
    public WorkflowExecutionResult resume(RunExecution runExecution, String workflowInstanceId) {
        RunState runState = runExecution.state();
        WorkflowSnapshot claimed = runState.requireClaimedWorkflow(workflowInstanceId);
        runState.enterWorkflow(claimed);
        try {
            return drive(runExecution);
        } finally {
            runState.exitWorkflow();
        }
    }

    private WorkflowExecutionResult drive(RunExecution runExecution) {
        RunState runState = runExecution.state();
        WorkflowSnapshot snapshot = runState.workflow();
        WorkflowGraph graph = graphs.stream()
                .filter(candidate -> candidate.workflowName().equals(snapshot.workflowName())
                        && candidate.definitionVersion() == snapshot.definitionVersion())
                .findFirst().orElseThrow(() -> new IllegalStateException("工作流定义版本不可用："
                        + snapshot.workflowName() + "@" + snapshot.definitionVersion()));
        while (true) {
            WorkflowSnapshot current = runState.workflow();
            WorkflowSnapshot next = graph.step(current, runExecution);
            if (next.pendingQuestion() != null) {
                // 暂停快照不单独开事务提交，而是随主对话 finishCompleted 在同一事务内原子落库。
                runState.recordWorkflowPause(new WorkflowPauseCommit(current, next));
                return WorkflowExecutionResult.paused(next.instanceId(), next.pendingQuestion());
            }
            if (WorkflowGraph.END.equals(next.nodeId())) {
                // 到达终点仍先独立落库为 COMPLETED，防止主 Agent 后续汇总失败回退已完成的工作流。
                store.completeWorkflow(runState.identity(), runState.runId(), current, next);
                runState.clearClaimedWorkflow();
                return WorkflowExecutionResult.completed((String) next.businessData().get("result"));
            }
            WorkflowSnapshot saved = store.advanceWorkflow(runState.identity(), runState.runId(), current, next);
            runState.clearClaimedWorkflow();
            runState.advanceWorkflow(saved);
        }
    }
}
