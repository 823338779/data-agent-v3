package com.dataagent.runtime.workflow;

import com.dataagent.model.agent.AgentState;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.exception.ReactIterationLimitException;
import com.dataagent.model.exception.ToolScopeChangedException;
import com.dataagent.model.persistence.AgentExecutionState;
import com.dataagent.model.persistence.CheckpointState;
import com.dataagent.model.persistence.ConversationRunStatus;
import com.dataagent.model.workflow.WorkflowBinding;
import com.dataagent.model.workflow.WorkflowHandoff;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.runtime.agent.RunExecution;
import com.dataagent.runtime.helper.ConversationTranscript;
import com.dataagent.runtime.persistence.ConversationStore;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;

/** 负责工作流实例的绑定、逐节点提交和结束。节点内部消息不进入公开对话。 */
@Slf4j
@RequiredArgsConstructor
public final class WorkflowRunner {
    private final ConversationStore store;
    private final List<WorkflowGraph> graphs;

    public void start(RunExecution run, String userInput, AgentState chat) {
        WorkflowHandoff handoff = chat.getWorkflowHandoff();
        WorkflowGraph graph = graphs.stream()
                .filter(candidate -> candidate.workflowName().equals(handoff.request().workflowName()))
                .reduce((previous, current) -> current)
                .orElseThrow(() -> new IllegalStateException("请选择当前运行已注册的工作流"));
        String request = userInput + "\n已确认的对话上下文：" + handoff.request().confirmedRequest();
        WorkflowSnapshot initial = graph.start(Map.of("request", request));
        CheckpointState checkpoint = ConversationTranscript.checkpoint(chat);
        WorkflowBinding binding = store.startWorkflow(run.identity(), run.sessionId(), run.runId(), initial,
                run.nextSequence(), run.modelIteration(), handoff.assistantMessageSequence(), handoff.receipts());
        // 绑定和启动回执在同一事务中，提交成功后才能通知前端。
        for (int i = 0; i < handoff.receipts().size(); i++) {
            run.toolCommitted(handoff.calls().get(i), handoff.receipts().get(i), null);
        }
        run.enterWorkflow(run.nextSequence() + handoff.receipts().size(), run.modelIteration());
        drive(run, binding, checkpoint);
    }

    public void resume(RunExecution run, String answerText, WorkflowBinding binding, CheckpointState previous) {
        // 直接提问的回执由存储层写在序号 1，Agent 提问则由工具批次自行提交。
        int nextSequence = binding.snapshot().activeReactState() == null ? 2 : 1;
        run.enterWorkflow(nextSequence, 1);
        drive(run, binding, append(previous, new UserMessage(answerText)));
    }

    private void drive(RunExecution run, WorkflowBinding binding, CheckpointState checkpoint) {
        try {
            WorkflowSnapshot snapshot = binding.snapshot();
            WorkflowGraph graph = graphs.stream()
                    .filter(candidate -> candidate.workflowName().equals(snapshot.workflowName())
                            && candidate.definitionVersion() == snapshot.definitionVersion())
                    .findFirst().orElseThrow(() -> new IllegalStateException("工作流定义版本不可用："
                            + snapshot.workflowName() + "@" + snapshot.definitionVersion()));
            while (true) {
                WorkflowSnapshot next = graph.step(binding.snapshot(), run);
                if (next.pendingQuestion() != null || WorkflowGraph.END.equals(next.nodeId())) {
                    finish(run, binding, next, checkpoint);
                    return;
                }
                binding = store.advanceWorkflow(run.identity(), run.runId(), binding, next);
            }
        } catch (ToolScopeChangedException failure) {
            store.rejectWorkflowResume(run.identity(), run.runId(), binding, failure.getMessage());
            run.error(failure.getMessage());
        } catch (ReactIterationLimitException limit) {
            store.finishWorkflowIncomplete(run.identity(), run.runId(), binding, ConversationRunStatus.ITERATION_LIMIT,
                    limit.getMessage(), run.nextSequence(), run.modelIteration());
            run.iterationLimit();
        } catch (RuntimeException failure) {
            log.warn("工作流执行异常：{}", failure.getClass().getSimpleName());
            String note = "工作流执行中断，已保存的草稿可以继续核对。";
            store.finishWorkflowIncomplete(run.identity(), run.runId(), binding, ConversationRunStatus.FAILED,
                    note, run.nextSequence(), run.modelIteration());
            run.error(note);
        }
    }

    private void finish(RunExecution run, WorkflowBinding binding, WorkflowSnapshot next, CheckpointState checkpoint) {
        PendingQuestion question = next.pendingQuestion();
        String text = question == null ? (String) next.businessData().get("result") : null;
        AssistantMessage answer;
        if (question == null) {
            answer = new AssistantMessage(text);
        } else if (next.activeReactState() == null) {
            answer = ConversationTranscript.workflowQuestion(question);
        } else {
            // Agent 的 ask_user 请求已经随批次写入公开历史。
            answer = new AssistantMessage("");
        }
        CheckpointState visible = append(checkpoint, question == null ? answer : new AssistantMessage(question.questionText()));
        store.finishWorkflow(run.identity(), run.runId(), binding, next, visible,
                run.nextSequence(), run.modelIteration(), answer);
        if (question == null) run.modelCompleted(text);
        else if (answer.hasToolCalls()) run.toolStarted(answer.getToolCalls().get(0));
        run.complete(text, question);
    }

    private CheckpointState append(CheckpointState checkpoint, Message message) {
        List<Message> messages = new ArrayList<>(checkpoint.executionState().messages());
        messages.add(message);
        return new CheckpointState(new AgentExecutionState(messages, null), checkpoint.businessData());
    }
}
