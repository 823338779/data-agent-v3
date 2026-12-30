package com.dataagent.runtime.agent;

import com.dataagent.model.agent.AcceptedRun;
import com.dataagent.model.agent.AgentEvent;
import com.dataagent.model.agent.AgentLoopState;
import com.dataagent.model.agent.ChatTurnResult;
import com.dataagent.model.agent.ReactRunResult;
import com.dataagent.model.agent.ReactRunScope;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.PendingToolBatch;
import com.dataagent.model.exception.ReactIterationLimitException;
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
import java.util.function.Consumer;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.stereotype.Component;

/**
 * 已受理聊天的唯一运行时。顶层平级调度主 ReactAgent 与 WorkflowRunner，并统一提交终态。
 */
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
            ChatTurnResult turnResult = executeTurn(runExecution, agent, chatState, claimedWorkflow, userInput);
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

    private ChatTurnResult executeTurn(RunExecution runExecution, ReactAgent agent, AgentLoopState chatState,
                                       WorkflowSnapshot claimedWorkflow, String userInput) {
        StartWorkflowResult nextWorkflow = null;
        if (claimedWorkflow == null) {
            ReactRunResult outcome = runMainAgent(runExecution, agent, chatState, userInput);
            if (!outcome.isWorkflowHandoff()) {
                return turnResultForChat(chatState);
            }
            nextWorkflow = outcome.workflowHandoff();
        }

        WorkflowSnapshot workflowToResume = claimedWorkflow;
        while (true) {
            int callModelIteration = runExecution.progress().modelCallCount();
            WorkflowExecutionResult workflowResult = workflowToResume != null
                    ? workflows.resume(runExecution, workflowToResume, userInput)
                    : workflows.start(runExecution, nextWorkflow, latestUserInput(chatState));
            workflowToResume = null;

            if (workflowResult.isPaused()) {
                chatState.setPendingToolBatch(
                        chatState.getPendingToolBatch().withWorkflowInstanceId(workflowResult.workflowInstanceId()));
                return ChatTurnResult.awaitingWorkflow(workflowResult.pauseCommit());
            }

            ReactRunResult summaryOutcome = agent.resumeAfterWorkflow(runExecution, chatState,
                    workflowResult.result(), workflowResult.durationMs(), callModelIteration);
            if (!summaryOutcome.isWorkflowHandoff()) {
                return turnResultForChat(chatState);
            }
            nextWorkflow = summaryOutcome.workflowHandoff();
        }
    }

    private ReactRunResult runMainAgent(RunExecution runExecution, ReactAgent agent, AgentLoopState chatState,
                                        String userInput) {
        String answerText = null;
        if (chatState.getPendingToolBatch() == null) {
            chatState.appendMessage(new UserMessage(userInput));
        } else {
            answerText = userInput;
        }
        return agent.run(runExecution, chatState, answerText, ReactRunScope.root());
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

    /**
     * 提问只展示正文，断点内仍保留原始调用批次。
     */
    private AssistantMessage visibleReply(AgentLoopState state, PendingQuestion question) {
        AssistantMessage reply = state.lastAssistant();
        if (question == null) {
            return reply;
        }
        String prefix = reply.getText().isBlank() ? "" : reply.getText() + "\n";
        return new AssistantMessage(prefix + question.questionText());
    }

    /**
     * 解析当前挂起批次对应的父工具调用 ID（ask_user 或 startWorkFlow）。
     */
    private String pendingToolCallId(AgentLoopState state) {
        PendingToolBatch pending = state.getPendingToolBatch();
        if (pending == null) {
            return null;
        }
        return state.lastAssistant().getToolCalls().get(pending.completedReceipts().size()).id();
    }
}
