package com.dataagent.app.conversation;

import com.dataagent.app.sandbox.SandboxWorkspaceCleaner;
import com.dataagent.model.account.AccountException;
import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AcceptedRun;
import com.dataagent.model.agent.AgentLoopState;
import com.dataagent.model.agent.RunContext;
import com.dataagent.model.api.ChatRequest;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.QuestionReply;
import com.dataagent.model.exception.ActiveConversationRunException;
import com.dataagent.model.exception.StaleQuestionReplyException;
import com.dataagent.model.persistence.ConversationRun;
import com.dataagent.model.persistence.ConversationSummary;
import com.dataagent.model.workflow.WorkflowNodeStatus;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.persistence.entity.ChatCheckpointEntity;
import com.dataagent.persistence.entity.ChatSessionEntity;
import com.dataagent.persistence.service.ChatCheckpointPersistenceService;
import com.dataagent.persistence.service.ChatRunPersistenceService;
import com.dataagent.persistence.service.ChatSessionPersistenceService;
import com.dataagent.persistence.service.GitChangeSetPersistenceService;
import com.dataagent.persistence.service.HistoryMessagePersistenceService;
import com.dataagent.persistence.service.UserAccountPersistenceService;
import com.dataagent.persistence.service.WorkflowInstancePersistenceService;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 负责会话生命周期管理、冷启动遗留运行中断以及新一轮提问的短事务受理。 */
@Service
@RequiredArgsConstructor
public class ConversationSessionService {

    private final UserAccountPersistenceService userAccountPersistenceService;
    private final ChatSessionPersistenceService chatSessionPersistenceService;
    private final ChatRunPersistenceService chatRunPersistenceService;
    private final ChatCheckpointPersistenceService chatCheckpointPersistenceService;
    private final WorkflowInstancePersistenceService workflowInstancePersistenceService;
    private final HistoryMessagePersistenceService historyMessagePersistenceService;
    private final GitChangeSetPersistenceService gitChangeSetPersistenceService;
    private final RunContextFactory runContextFactory;
    private final ObjectProvider<SandboxWorkspaceCleaner> sandboxWorkspaceCleaner;

    @Transactional
    public AcceptedRun acceptChatTurn(AccountIdentity identity, ChatRequest request) {
        UUID userId = identity.userId();
        String sessionId = request.getSessionId();
        String userMessageText = request.getMessage();
        QuestionReply questionReply = request.getQuestionReply();

        ChatSessionEntity session = lockAccountAndEnsureIdleSession(userId, sessionId, userMessageText);
        AgentLoopState restoredState = restoreCheckpointAndLinkWaitingWorkflow(userId, sessionId);
        validateQuestionReply(restoredState, questionReply, userMessageText);

        RunContext runContext = runContextFactory.create(identity, session, request, questionReply != null);
        createRunAndClaimWaitingWorkflow(userId, sessionId, runContext.runId(), restoredState);
        recordAcceptedTurnHistory(userId, sessionId, runContext.runId(), userMessageText, restoredState);
        return new AcceptedRun(runContext, restoredState);
    }

    public List<ConversationSummary> listRecentConversations(AccountIdentity identity) {
        return chatSessionPersistenceService.recent(identity.userId()).stream()
                .map(ChatSessionEntity::toSummary)
                .toList();
    }

    public void renameConversation(AccountIdentity identity, String sessionId, String title) {
        if (!chatSessionPersistenceService.rename(identity.userId(), sessionId, title)) {
            throw new AccountException(404, "NOT_FOUND", "会话不存在");
        }
    }

    @Transactional
    public void deleteIdleConversation(AccountIdentity identity, String sessionId) {
        UUID userId = identity.userId();
        lockAccount(userId);
        if (!chatSessionPersistenceService.lock(userId, sessionId)) {
            throw new AccountException(404, "NOT_FOUND", "会话不存在");
        }
        if (chatRunPersistenceService.hasActive(userId, sessionId)) {
            throw new ActiveConversationRunException();
        }
        if (gitChangeSetPersistenceService.hasSubmitting(userId, sessionId)) {
            throw new AccountException(409, "COMMIT_PENDING", "提交结果尚未确认");
        }
        SandboxWorkspaceCleaner cleaner = sandboxWorkspaceCleaner.getIfAvailable();
        if (cleaner != null) {
            cleaner.cleanBeforeSessionDelete(userId, sessionId);
        }
        chatSessionPersistenceService.delete(userId, sessionId);
    }

    @Transactional
    public void interruptLeftoverRunsOnStartup() {
        // 单实例冷启动：中断上次进程遗留的 RUNNING 实例与 Run；WAITING 工作流已随 COMPLETED 原子提交，直接保留。
        workflowInstancePersistenceService.interruptActive();
        chatRunPersistenceService.interruptActive(ConversationRun.RESTART_NOTE);
    }

    private ChatSessionEntity lockAccountAndEnsureIdleSession(UUID userId, String sessionId, String userMessageText) {
        lockAccount(userId);
        chatSessionPersistenceService.createIfAbsent(userId, sessionId, ConversationSummary.titleFrom(userMessageText));
        ChatSessionEntity session = chatSessionPersistenceService.lockAndGet(userId, sessionId);
        if (session == null) {
            throw new AccountException(404, "NOT_FOUND", "会话不存在");
        }
        if (chatRunPersistenceService.hasActive(userId, sessionId)) {
            throw new ActiveConversationRunException();
        }
        return session;
    }

    private AgentLoopState restoreCheckpointAndLinkWaitingWorkflow(UUID userId, String sessionId) {
        Optional<ChatCheckpointEntity> checkpoint = chatCheckpointPersistenceService.getLatestCompleted(userId, sessionId);
        AgentLoopState state = checkpoint.map(chatCheckpointPersistenceService::decode).orElse(null);
        String linkedWorkflowId = checkpoint.map(ChatCheckpointEntity::getWorkflowInstanceId).orElse(null);
        if (state != null && linkedWorkflowId != null) {
            WorkflowSnapshot waiting = workflowInstancePersistenceService.waiting(userId, sessionId).orElse(null);
            if (WorkflowPauseSupport.matchesWaitingWorkflow(linkedWorkflowId, waiting)) {
                state.setActiveWorkflow(waiting);
            } else {
                state = WorkflowPauseSupport.closeExpiredWorkflowPause(state);
            }
        }
        return state;
    }

    private static void validateQuestionReply(AgentLoopState state, QuestionReply questionReply, String userMessageText) {
        PendingQuestion pendingQuestion = state == null ? null : state.pendingQuestion();
        boolean validReply = pendingQuestion == null
                ? questionReply == null
                : pendingQuestion.accepts(questionReply, userMessageText);
        if (!validReply) {
            throw new StaleQuestionReplyException();
        }
    }

    private void createRunAndClaimWaitingWorkflow(UUID userId, String sessionId, String runId, AgentLoopState state) {
        chatRunPersistenceService.create(userId, runId, sessionId);
        if (state != null && state.inWorkflow()) {
            WorkflowSnapshot claimed = workflowInstancePersistenceService.claim(
                    userId, sessionId, runId, state.getActiveWorkflow());
            state.setActiveWorkflow(claimed);
        }
    }

    private void recordAcceptedTurnHistory(UUID userId, String sessionId, String runId,
            String userMessageText, AgentLoopState state) {
        historyMessagePersistenceService.append(userId, sessionId, runId, new UserMessage(userMessageText));
        if (state != null && state.inWorkflow()) {
            historyMessagePersistenceService.appendNode(userId, sessionId, runId,
                    state.getActiveWorkflow().progress(WorkflowNodeStatus.RUNNING, null));
        }
        chatSessionPersistenceService.touch(userId, sessionId);
    }

    private void lockAccount(UUID userId) {
        if (!userAccountPersistenceService.lock(userId)) {
            throw new AccountException(404, "NOT_FOUND", "未找到请求的资源。");
        }
    }
}
