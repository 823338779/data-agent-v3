package com.dataagent.runtime.agent;

import com.dataagent.model.agent.AcceptedRun;
import com.dataagent.model.agent.AgentEvent;
import com.dataagent.model.agent.AgentLoopState;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.PendingToolBatch;
import com.dataagent.model.chat.QuestionReply;
import com.dataagent.model.chat.UserAnswer;
import com.dataagent.model.exception.ReactIterationLimitException;
import com.dataagent.model.exception.ToolScopeChangedException;
import com.dataagent.model.persistence.ConversationRunStatus;
import com.dataagent.model.workflow.WorkflowNodeStatus;
import com.dataagent.model.workflow.WorkflowPauseCommit;
import com.dataagent.runtime.persistence.ConversationStore;
import com.dataagent.runtime.workflow.WorkflowRunner;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.stereotype.Component;

/** 已受理聊天的唯一入口。工作流作为主 Agent 的可暂停工具执行，终态统一由主 Agent 提交。 */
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

    public void run(AcceptedRun acceptedRun, String userInput, QuestionReply reply, Consumer<AgentEvent> events) {
        RunExecution runExecution = new RunExecution(acceptedRun.context(), acceptedRun.claimedWorkflow(), events, store);
        RunWorkflowTrack workflowTrack = runExecution.workflow();
        runExecution.events().started();
        try {
            ReactAgent agent = chatAgent.orElseThrow();
            AgentLoopState chatState = acceptedRun.restoredChatState();
            if (chatState == null) {
                chatState = new AgentLoopState(List.of(new SystemMessage(agent.systemPrompt())));
            }
            UserAnswer answer = null;
            PendingToolBatch pending = chatState.getPendingToolBatch();
            if (pending == null || pending.hasRemainingToolsAfterAnswer()) {
                chatState.appendMessage(new UserMessage(userInput));
            } else {
                answer = new UserAnswer(reply, userInput, Instant.now().toString());
            }
            agent.run(runExecution, chatState, answer, workflows);
            WorkflowPauseCommit pause = workflowTrack.pendingPauseCommit();
            PendingQuestion question = pause == null ? chatState.pendingQuestion() : pause.next().pendingQuestion();
            AssistantMessage visible = visibleReply(chatState, question);
            runExecution.persistence().finishCompleted(chatState, visible, pause);
            if (pause != null) {
                runExecution.events().endActiveNode(WorkflowNodeStatus.WAITING, null);
            }
            runExecution.events().modelCompleted(visible.getText());
            runExecution.events().complete(visible.getText(), question, pendingToolCallId(chatState));
        } catch (ReactIterationLimitException limit) {
            runExecution.persistence().finishIncomplete(ConversationRunStatus.ITERATION_LIMIT, limit.getMessage());
            runExecution.events().endActiveNode(WorkflowNodeStatus.ITERATION_LIMIT, limit.getMessage());
            runExecution.events().iterationLimit();
        } catch (ToolScopeChangedException failure) {
            log.warn("对话运行异常：{}", failure.getClass().getSimpleName());
            String note = failure.getMessage();
            WorkflowNodeStatus nodeStatus = WorkflowNodeStatus.FAILED;
            try {
                if (workflowTrack.claimedForResume() != null) {
                    runExecution.persistence().rejectWorkflowResume(workflowTrack.claimedForResume(), note);
                    nodeStatus = WorkflowNodeStatus.WAITING;
                } else {
                    runExecution.persistence().finishIncomplete(ConversationRunStatus.FAILED, note);
                }
            } catch (RuntimeException storageFailure) {
                log.warn("写入失败终态异常：{}", storageFailure.getClass().getSimpleName());
            }
            runExecution.events().endActiveNode(nodeStatus, nodeStatus == WorkflowNodeStatus.WAITING ? null : note);
            runExecution.events().error(note);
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
