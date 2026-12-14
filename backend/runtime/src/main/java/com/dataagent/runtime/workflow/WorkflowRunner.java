package com.dataagent.runtime.workflow;

import com.dataagent.model.agent.AgentState;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.exception.ReactIterationLimitException;
import com.dataagent.model.exception.ToolScopeChangedException;
import com.dataagent.model.persistence.ConversationRunStatus;
import com.dataagent.model.workflow.WorkflowHandoff;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.runtime.agent.RunExecution;
import com.dataagent.runtime.agent.RunState;
import com.dataagent.runtime.helper.ConversationTranscript;
import com.dataagent.runtime.persistence.ConversationStore;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;

/** 负责工作流实例的绑定、逐节点提交和结束。节点内部消息不进入公开对话。 */
@Slf4j
@RequiredArgsConstructor
public final class WorkflowRunner {
    private final ConversationStore store;
    private final List<WorkflowGraph> graphs;

    public void start(RunExecution run, String userInput, WorkflowHandoff handoff) {
        RunState runState = run.state();
        WorkflowGraph graph = graphs.stream()
                .filter(candidate -> candidate.workflowName().equals(handoff.request().workflowName()))
                .reduce((previous, current) -> current)
                .orElseThrow(() -> new IllegalStateException("请选择当前运行已注册的工作流"));
        String request = userInput + "\n已确认的对话上下文：" + handoff.request().confirmedRequest();
        WorkflowSnapshot initial = graph.start(Map.of("request", request));
        WorkflowSnapshot current = store.startWorkflow(runState.identity(), runState.sessionId(), runState.runId(), initial,
                runState.nextSequence(), runState.modelIteration(), handoff.assistantMessageSequence(), handoff.receipts());
        // 绑定和启动回执在同一事务中，提交成功后才能通知前端。
        for (int i = 0; i < handoff.receipts().size(); i++) {
            run.events().toolCommitted(runState.modelIteration(), handoff.calls().get(i), handoff.receipts().get(i), null);
        }
        runState.enterWorkflow(current, runState.nextSequence() + handoff.receipts().size(), runState.modelIteration());
        drive(run);
    }

    public void resume(RunExecution run, String answerText) {
        RunState runState = run.state();
        // 直接提问的回执由存储层写在序号 1，Agent 提问则由工具批次自行提交。
        int nextSequence = runState.workflow().activeAgentName() == null ? 2 : 1;
        runState.enterWorkflow(runState.workflow(), nextSequence, 1);
        runState.chatState().appendMessage(new UserMessage(answerText));
        drive(run);
    }

    private void drive(RunExecution run) {
        RunState runState = run.state();
        try {
            WorkflowSnapshot snapshot = runState.workflow();
            WorkflowGraph graph = graphs.stream()
                    .filter(candidate -> candidate.workflowName().equals(snapshot.workflowName())
                            && candidate.definitionVersion() == snapshot.definitionVersion())
                    .findFirst().orElseThrow(() -> new IllegalStateException("工作流定义版本不可用："
                            + snapshot.workflowName() + "@" + snapshot.definitionVersion()));
            while (true) {
                WorkflowSnapshot current = runState.workflow();
                WorkflowSnapshot next = graph.step(current, run);
                if (next.pendingQuestion() != null || WorkflowGraph.END.equals(next.nodeId())) {
                    finish(run, next);
                    return;
                }
                WorkflowSnapshot saved = store.advanceWorkflow(runState.identity(), runState.runId(), current, next);
                runState.advanceWorkflow(saved);
            }
        } catch (ToolScopeChangedException failure) {
            store.rejectWorkflowResume(runState.identity(), runState.runId(), runState.workflow(), failure.getMessage());
            run.events().error(runState.modelIteration(), failure.getMessage());
        } catch (ReactIterationLimitException limit) {
            store.finishWorkflowIncomplete(runState.identity(), runState.runId(), runState.workflow(), ConversationRunStatus.ITERATION_LIMIT,
                    limit.getMessage(), runState.nextSequence(), runState.modelIteration());
            run.events().iterationLimit(runState.modelIteration());
        } catch (RuntimeException failure) {
            log.warn("工作流执行异常：{}", failure.getClass().getSimpleName());
            String note = "工作流执行中断，已保存的草稿可以继续核对。";
            store.finishWorkflowIncomplete(runState.identity(), runState.runId(), runState.workflow(), ConversationRunStatus.FAILED,
                    note, runState.nextSequence(), runState.modelIteration());
            run.events().error(runState.modelIteration(), note);
        }
    }

    private void finish(RunExecution run, WorkflowSnapshot next) {
        RunState runState = run.state();
        PendingQuestion question = next.pendingQuestion();
        String text = question == null ? (String) next.businessData().get("result") : null;
        AssistantMessage answer;
        if (question == null) {
            answer = new AssistantMessage(text);
        } else if (next.activeAgentName() == null) {
            answer = ConversationTranscript.workflowQuestion(question);
        } else {
            // Agent 的 ask_user 请求已经随批次写入公开历史。
            answer = new AssistantMessage("");
        }
        AgentState checkpoint = runState.chatState();
        checkpoint.setPendingToolBatch(null);
        checkpoint.appendMessage(question == null ? answer : new AssistantMessage(question.questionText()));
        store.finishWorkflow(runState.identity(), runState.runId(), runState.workflow(), next, checkpoint,
                runState.nextSequence(), runState.modelIteration(), answer);
        if (question == null) run.events().modelCompleted(runState.modelIteration(), text);
        else if (answer.hasToolCalls()) run.events().toolStarted(runState.modelIteration(), answer.getToolCalls().get(0));
        run.events().complete(runState.modelIteration(), text, question);
    }
}
