package com.dataagent.runtime.agent;

import com.dataagent.model.agent.AcceptedRun;
import com.dataagent.model.agent.AgentEvent;
import com.dataagent.model.agent.AgentLoopState;
import com.dataagent.model.agent.ChatTurnResult;
import com.dataagent.model.agent.ReactRunResult;
import com.dataagent.model.agent.ReactRunScope;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.PendingToolBatch;
import com.dataagent.model.chat.UserAnswer;
import com.dataagent.model.exception.ReactIterationLimitException;
import com.dataagent.model.exception.StaleQuestionReplyException;
import com.dataagent.model.persistence.ConversationRunStatus;
import com.dataagent.model.tool.StartWorkflowResult;
import com.dataagent.model.workflow.WorkflowExecutionResult;
import com.dataagent.model.workflow.WorkflowNodeStatus;
import com.dataagent.model.workflow.WorkflowPauseCommit;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.runtime.persistence.ConversationStore;
import com.dataagent.runtime.workflow.WorkflowRunner;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.stereotype.Component;

/** 已受理聊天的唯一运行时。顶层平级调度主 ReactAgent 与 WorkflowRunner，统一校验待答与提交终态。 */
@Slf4j
@Component
@RequiredArgsConstructor
public final class ChatRuntime {
    private final Optional<ReactAgent> chatAgent;
    private final WorkflowRunner workflows;
    private final ConversationStore store;

    public boolean configured() {
        return chatAgent.isPresent();
    }

    public void run(AcceptedRun acceptedRun, String userInput, Consumer<AgentEvent> events) {
        RunExecution runExecution = new RunExecution(acceptedRun.context(), events, store);
        runExecution.events().started();
        try {
            ReactAgent agent = chatAgent.orElseThrow();
            AgentLoopState chatState = acceptedRun.restoredChatState();
            if (chatState == null) {
                chatState = new AgentLoopState(List.of(new SystemMessage(agent.systemPrompt())));
            }
            WorkflowSnapshot claimedWorkflow = acceptedRun.claimedWorkflow();
            UserAnswer answer = acceptedRun.pendingAnswer();
            verifyTurnAnswer(claimedWorkflow, chatState, answer);

            ChatTurnResult turnResult = claimedWorkflow != null
                    ? runWorkflowTurn(runExecution, agent, chatState, claimedWorkflow, answer)
                    : runChatTurn(runExecution, agent, chatState, answer, userInput);
            finishTurn(runExecution, chatState, turnResult);
        } catch (ReactIterationLimitException limit) {
            runExecution.persistence().finishIncomplete(ConversationRunStatus.ITERATION_LIMIT, limit.getMessage());
            runExecution.events().endActiveNode(WorkflowNodeStatus.ITERATION_LIMIT, limit.getMessage());
            runExecution.events().iterationLimit();
        } catch (RuntimeException failure) {
            log.warn("对话运行异常：{}", failure.getClass().getSimpleName());
            String note = "本轮未完成，请检查模型或对话存储后重试。";
            try {
                runExecution.persistence().finishIncomplete(ConversationRunStatus.FAILED, note);
            } catch (RuntimeException storageFailure) {
                log.warn("写入失败终态异常：{}", storageFailure.getClass().getSimpleName());
            }
            runExecution.events().endActiveNode(WorkflowNodeStatus.FAILED, note);
            runExecution.events().error(note);
        }
    }

    /** 无论问题来自主 Agent 还是工作流，统一在入口校验答复与当前唯一待答问题是否匹配。 */
    private static void verifyTurnAnswer(WorkflowSnapshot claimedWorkflow, AgentLoopState chatState, UserAnswer answer) {
        PendingQuestion expected = claimedWorkflow != null ? claimedWorkflow.pendingQuestion() : chatState.pendingQuestion();
        if (expected == null) {
            if (answer != null) {
                throw new StaleQuestionReplyException();
            }
            return;
        }
        if (answer == null || !expected.accepts(answer.questionReply(), answer.answerText())) {
            throw new StaleQuestionReplyException();
        }
    }

    private ChatTurnResult runWorkflowTurn(RunExecution runExecution, ReactAgent agent, AgentLoopState chatState,
            WorkflowSnapshot claimedWorkflow, UserAnswer answer) {
        long started = System.nanoTime();
        WorkflowExecutionResult workflowResult = workflows.resume(runExecution, claimedWorkflow, answer);
        return driveWorkflowAndSummarize(runExecution, agent, chatState, workflowResult, started, answer.receivedAt(), 0);
    }

    private ChatTurnResult runChatTurn(RunExecution runExecution, ReactAgent agent, AgentLoopState chatState,
            UserAnswer answer, String userInput) {
        if (answer == null) {
            chatState.appendMessage(new UserMessage(userInput));
        }
        ReactRunResult outcome = agent.run(runExecution, chatState, answer, ReactRunScope.root());
        if (!outcome.isWorkflowHandoff()) {
            return turnResultForChat(chatState);
        }
        long started = System.nanoTime();
        int callModelIteration = runExecution.progress().modelCallCount();
        WorkflowExecutionResult workflowResult = startWorkflow(runExecution, chatState, outcome.workflowHandoff());
        return driveWorkflowAndSummarize(runExecution, agent, chatState, workflowResult, started, null, callModelIteration);
    }

    private ChatTurnResult driveWorkflowAndSummarize(RunExecution runExecution, ReactAgent agent, AgentLoopState chatState,
            WorkflowExecutionResult workflowResult, long startedNanos, String receivedAt, int callModelIteration) {
        WorkflowExecutionResult currentResult = workflowResult;
        long currentStarted = startedNanos;
        String currentReceivedAt = receivedAt;
        int currentCallIteration = callModelIteration;
        while (true) {
            if (currentResult.isPaused()) {
                WorkflowPauseCommit pause = currentResult.pauseCommit();
                chatState.setPendingToolBatch(chatState.getPendingToolBatch().withWorkflowInstanceId(currentResult.workflowInstanceId()));
                return ChatTurnResult.awaitingWorkflow(pause);
            }
            long durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - currentStarted);
            ReactRunResult summaryOutcome = agent.resumeAfterWorkflow(runExecution, chatState,
                    currentResult.result(), durationMs, currentReceivedAt, currentCallIteration);
            if (!summaryOutcome.isWorkflowHandoff()) {
                return turnResultForChat(chatState);
            }
            currentStarted = System.nanoTime();
            currentReceivedAt = null;
            currentCallIteration = runExecution.progress().modelCallCount();
            currentResult = startWorkflow(runExecution, chatState, summaryOutcome.workflowHandoff());
        }
    }

    private WorkflowExecutionResult startWorkflow(RunExecution runExecution, AgentLoopState chatState,
            StartWorkflowResult handoff) {
        return workflows.start(runExecution, handoff, latestUserInput(chatState));
    }

    private static ChatTurnResult turnResultForChat(AgentLoopState chatState) {
        PendingQuestion question = chatState.pendingQuestion();
        return question == null ? ChatTurnResult.completed() : ChatTurnResult.awaitingChat(question);
    }

    private void finishTurn(RunExecution runExecution, AgentLoopState chatState, ChatTurnResult turnResult) {
        PendingQuestion question = turnResult.pendingQuestion();
        WorkflowPauseCommit pause = turnResult.pauseCommit();
        AssistantMessage visible = visibleReply(chatState, question);
        runExecution.persistence().finishCompleted(chatState, visible, pause);
        if (pause != null) {
            runExecution.events().endActiveNode(WorkflowNodeStatus.WAITING, null);
        }
        runExecution.events().modelCompleted(visible.getText());
        runExecution.events().complete(visible.getText(), question, pendingToolCallId(chatState));
    }

    private static String latestUserInput(AgentLoopState state) {
        AssistantMessage batch = state.lastAssistant();
        return state.messages().stream()
                .takeWhile(message -> message != batch)
                .filter(UserMessage.class::isInstance)
                .reduce((previous, latest) -> latest)
                .map(Message::getText)
                .orElse("");
    }

    /** 提问只展示正文，断点内仍保留原始调用批次。 */
    private AssistantMessage visibleReply(AgentLoopState state, PendingQuestion question) {
        AssistantMessage reply = state.lastAssistant();
        if (question == null) {
            return reply;
        }
        String prefix = reply.getText().isBlank() ? "" : reply.getText() + "\n";
        return new AssistantMessage(prefix + question.questionText());
    }

    /** 解析当前挂起批次对应的父工具调用 ID（ask_user 或 startWorkFlow）。 */
    private String pendingToolCallId(AgentLoopState state) {
        PendingToolBatch pending = state.getPendingToolBatch();
        if (pending == null) {
            return null;
        }
        return state.lastAssistant().getToolCalls().get(pending.completedReceipts().size()).id();
    }
}
