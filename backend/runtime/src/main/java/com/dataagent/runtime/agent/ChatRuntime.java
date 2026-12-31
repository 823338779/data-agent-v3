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
import com.dataagent.model.workflow.WorkflowExecutionResult;
import com.dataagent.model.workflow.WorkflowNodeStatus;
import com.dataagent.model.workflow.WorkflowPauseCommit;
import com.dataagent.runtime.persistence.RunExecutionStore;
import com.dataagent.runtime.workflow.WorkflowRunner;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.stereotype.Component;

/**
 * 已受理聊天的唯一运行时。依据主 AgentLoopState 快照链表调度主 ReactAgent 与 WorkflowRunner，并统一提交终态。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public final class ChatRuntime {
    private final Optional<ReactAgent> chatAgent;
    private final WorkflowRunner workflows;
    private final RunExecutionStore store;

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
            ChatTurnResult turnResult = executeTurn(runExecution, agent, chatState, userInput);
            finishTurn(runExecution, chatState, turnResult);
        } catch (ReactIterationLimitException limit) {
            runExecution.persistence().abortRunWithoutCheckpoint(ConversationRunStatus.ITERATION_LIMIT, limit.getMessage());
            runExecution.events().endActiveNode(WorkflowNodeStatus.ITERATION_LIMIT, limit.getMessage());
            runExecution.events().iterationLimit();
        } catch (RuntimeException failure) {
            log.warn("对话运行异常：{}", failure.getClass().getSimpleName());
            String note = "本轮未完成，请检查模型或对话存储后重试。";
            try {
                runExecution.persistence().abortRunWithoutCheckpoint(ConversationRunStatus.FAILED, note);
            } catch (RuntimeException storageFailure) {
                log.warn("写入失败终态异常：{}", storageFailure.getClass().getSimpleName());
            }
            runExecution.events().endActiveNode(WorkflowNodeStatus.FAILED, note);
            runExecution.events().error(note);
        }
    }

    private ChatTurnResult executeTurn(RunExecution runExecution, ReactAgent agent, AgentLoopState chatState,
            String userInput) {
        int callModelIteration = runExecution.progress().modelCallCount();
        WorkflowExecutionResult workflowResult;
        if (chatState.inWorkflow()) {
            workflowResult = workflows.resume(runExecution, chatState, userInput);
        } else {
            ReactRunResult outcome = runMainAgent(runExecution, agent, chatState, userInput);
            if (!outcome.isWorkflowHandoff()) {
                return ChatTurnResult.completed();
            }
            callModelIteration = runExecution.progress().modelCallCount();
            workflowResult = workflows.start(runExecution, chatState, outcome.workflowHandoff());
        }

        if (workflowResult.isPaused()) {
            return ChatTurnResult.awaitingWorkflow(workflowResult.pauseCommit());
        }
        agent.resumeAfterWorkflow(runExecution, chatState,
                workflowResult.result(), workflowResult.durationMs(), callModelIteration);
        return ChatTurnResult.completed();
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

    private void finishTurn(RunExecution runExecution, AgentLoopState chatState, ChatTurnResult turnResult) {
        PendingQuestion question = chatState.pendingQuestion();
        WorkflowPauseCommit pause = turnResult.pauseCommit();
        AssistantMessage visible = visibleReply(runExecution, chatState, question);
        if (pause == null) {
            runExecution.persistence().completeRunWithCheckpoint(chatState, visible);
        } else {
            runExecution.persistence().pauseWorkflowAndCompleteRunWithCheckpoint(chatState, visible, pause);
            runExecution.events().endActiveNode(WorkflowNodeStatus.WAITING, null);
        }
        runExecution.events().modelCompleted(visible.getText());
        runExecution.events().complete(visible.getText(), question, pendingToolCallId(chatState));
    }

    /**
     * 提问只展示正文；仅当挂起批次在本 Run 发起时拼接助手引导语，跨 Run 恢复产生的新问题不重复展示旧引导语。
     */
    private AssistantMessage visibleReply(RunExecution runExecution, AgentLoopState state, PendingQuestion question) {
        AssistantMessage reply = state.lastAssistant();
        if (question == null) {
            return reply;
        }
        PendingToolBatch pending = state.getPendingToolBatch();
        boolean sameRunOrigin = pending != null && runExecution.runContext().runId().equals(pending.origin().runId());
        String prefix = !sameRunOrigin || reply.getText().isBlank() ? "" : reply.getText() + "\n";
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
        return pending.pausedToolCall(state.lastAssistant()).id();
    }
}
