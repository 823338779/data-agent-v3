package com.dataagent.app.conversation;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AcceptedRun;
import com.dataagent.model.agent.AgentLoopState;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.PendingToolBatch;
import com.dataagent.model.persistence.ConversationHistoryView;
import com.dataagent.model.persistence.ConversationRunStatus;
import com.dataagent.model.persistence.RunMessageCursor;
import com.dataagent.model.tool.ToolBatchOrigin;
import com.dataagent.model.workflow.WorkflowNodeStatus;
import com.dataagent.model.workflow.WorkflowPauseCommit;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.persistence.entity.ChatSessionEntity;
import com.dataagent.persistence.service.WorkflowInstancePersistenceService;
import com.dataagent.runtime.helper.ConversationTranscript;
import com.dataagent.runtime.persistence.RunExecutionStore;
import com.dataagent.runtime.workflow.WorkflowGraph;
import java.lang.reflect.Method;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConversationPersistenceContractTest {

    @Test
    void workflowStoreExposesNonLockingFindWaitingAndRunExecutionStoreHasNoStandalonePauseMethod() throws NoSuchMethodException {
        Method findWaiting = WorkflowInstancePersistenceService.class.getMethod("findWaiting", UUID.class, String.class);
        assertNotNull(findWaiting);
        assertEquals(List.of("RUNNING"), WorkflowInstancePersistenceService.INCOMPLETE_TARGET_STATUSES);
        assertTrue(Arrays.stream(RunExecutionStore.class.getMethods())
                .noneMatch(method -> "pauseWorkflow".equals(method.getName())));
    }

    @Test
    void historyQueryUsesRepeatableReadOnlyTransactionAndAcceptTurnDoesNotTakeEventConsumer() throws NoSuchMethodException {
        Method historyView = ConversationHistoryQueryService.class.getMethod(
                "findConversationHistoryView", AccountIdentity.class, String.class);
        Transactional transactional = historyView.getAnnotation(Transactional.class);
        assertNotNull(transactional);
        assertTrue(transactional.readOnly());
        assertEquals(Isolation.REPEATABLE_READ, transactional.isolation());

        List<Method> acceptMethods = Arrays.stream(ConversationSessionService.class.getMethods())
                .filter(method -> method.getName().equals("acceptChatTurn"))
                .toList();
        assertFalse(acceptMethods.isEmpty());
        for (Method method : acceptMethods) {
            assertEquals(AcceptedRun.class, method.getReturnType());
            assertTrue(Arrays.stream(method.getParameterTypes()).noneMatch(Consumer.class::equals));
        }
    }

    @Test
    void workflowPauseRequiresMatchingInstanceAndOpenQuestion() {
        WorkflowSnapshot initial = WorkflowSnapshot.start("dbt-modeling", 1, "review", Map.of());
        WorkflowSnapshot waiting = initial.withHumanQuestion(new PendingQuestion("review-2", "第二次审阅", List.of()), Map.of());
        WorkflowSnapshot other = WorkflowSnapshot.start("dbt-modeling", 1, "review", Map.of())
                .withHumanQuestion(waiting.pendingQuestion(), Map.of());

        assertTrue(WorkflowPauseSupport.matchesWaitingWorkflow(waiting.instanceId(), waiting));
        assertFalse(WorkflowPauseSupport.matchesWaitingWorkflow(initial.instanceId(), initial));
        assertFalse(WorkflowPauseSupport.matchesWaitingWorkflow(waiting.instanceId(), other));
        assertFalse(WorkflowPauseSupport.matchesWaitingWorkflow(waiting.instanceId(), null));
        assertFalse(WorkflowPauseSupport.matchesWaitingWorkflow(null, waiting));
    }

    @Test
    void closeExpiredWorkflowPauseTruncatesTrailingCallsClearsActiveWorkflowAndPreservesOriginalState() {
        ToolCall preCall = new ToolCall("c-pre", "function", "search", "{}");
        ToolCall wfCall = new ToolCall("c-wf", "function", "startWorkFlow", "{}");
        ToolCall tailCall = new ToolCall("c-tail", "function", "memory_search", "{}");
        ToolResultPart preReceipt = ConversationTranscript.toolResult(preCall, "found");
        AssistantMessage assistant = AssistantMessage.builder().toolCalls(List.of(preCall, wfCall, tailCall)).build();
        AgentLoopState original = new AgentLoopState(List.of(new UserMessage("开始"), assistant));
        original.setPendingToolBatch(PendingToolBatch.awaitingToolResult(
                List.of(preReceipt), new ToolBatchOrigin("r1", 1)));
        original.setActiveWorkflow(WorkflowSnapshot.start("dbt-modeling", 1, "review", Map.of()));

        AgentLoopState closed = WorkflowPauseSupport.closeExpiredWorkflowPause(original);
        assertNotNull(original.getPendingToolBatch());
        assertNotNull(original.getActiveWorkflow());
        assertEquals(3, original.lastAssistant().getToolCalls().size());

        assertNull(closed.getPendingToolBatch());
        assertNull(closed.getActiveWorkflow());
        assertEquals(List.of(preCall, wfCall), ((AssistantMessage) closed.messages().get(1)).getToolCalls());
        ToolResponseMessage response = (ToolResponseMessage) closed.messages().get(2);
        assertEquals(List.of("c-pre", "c-wf"), response.getResults().stream().map(ToolResultPart::id).toList());
        assertEquals("工作流暂停点已失效，无法恢复", response.getResults().get(1).toToolResponse().responseData());
    }

    @Test
    void buildHistoryViewClearsPendingToolMetadataWhenWaitingWorkflowHasExpired() {
        ChatSessionEntity session = new ChatSessionEntity();
        session.setSessionId("s-1");
        session.setTitle("测试会话");
        session.setUpdatedAt(Instant.parse("2026-12-30T12:00:00Z"));

        ToolCall wfCall = new ToolCall("call-wf", "function", "startWorkFlow", "{}");
        AssistantMessage batch = AssistantMessage.builder().toolCalls(List.of(wfCall)).build();
        WorkflowSnapshot waiting = WorkflowSnapshot.start("dbt-modeling", 1, "review", Map.of())
                .withHumanQuestion(new PendingQuestion("q-1", "请审阅", List.of()), Map.of());

        AgentLoopState activeState = new AgentLoopState(List.of(new UserMessage("开始"), batch));
        activeState.setPendingToolBatch(PendingToolBatch.awaitingToolResult(
                List.of(), new ToolBatchOrigin("run-origin", 2)));
        ConversationHistoryView activeView = ConversationHistoryQueryService.buildHistoryView(
                session, List.of(), activeState, waiting.instanceId(), waiting, null);
        assertEquals(waiting.pendingQuestion(), activeView.getPendingQuestion());
        assertEquals("call-wf", activeView.getPendingToolCallId());
        assertEquals("run-origin", activeView.getPendingToolOriginRunId());

        AgentLoopState expiredState = new AgentLoopState(List.of(new UserMessage("开始"), batch));
        expiredState.setPendingToolBatch(PendingToolBatch.awaitingToolResult(
                List.of(), new ToolBatchOrigin("run-origin", 2)));
        ConversationHistoryView expiredView = ConversationHistoryQueryService.buildHistoryView(
                session, List.of(), expiredState, waiting.instanceId(), null, null);
        assertNull(expiredView.getPendingQuestion());
        assertNull(expiredView.getPendingToolCallId());
        assertNull(expiredView.getPendingToolOriginRunId());
    }

    @Test
    void postgresRunExecutionStoreValidatesWorkflowAndTerminalInvariantsBeforeTouchingDatabase() {
        PostgresRunExecutionStore store = new PostgresRunExecutionStore(null, null, null, null, null);
        AccountIdentity identity = new AccountIdentity(UUID.randomUUID());
        RunMessageCursor cursor = new RunMessageCursor(identity, "run-1", 2, 1);
        AgentLoopState state = new AgentLoopState(List.of());
        AssistantMessage answer = new AssistantMessage("回复");
        WorkflowSnapshot running = WorkflowSnapshot.start("dbt-modeling", 1, "draft", Map.of());
        WorkflowSnapshot waiting = running.withHumanQuestion(new PendingQuestion("q-1", "确认？", List.of()), Map.of());

        assertThrows(IllegalArgumentException.class, () -> store.pauseWorkflowAndCompleteRunWithCheckpoint(
                cursor, state, answer, null));
        assertThrows(IllegalArgumentException.class, () -> store.pauseWorkflowAndCompleteRunWithCheckpoint(
                cursor, state, answer, new WorkflowPauseCommit(running, running.nextNode("review", Map.of()))));

        assertThrows(IllegalArgumentException.class, () -> store.completeWorkflowAndRecordNodeEvent(
                identity, "run-1", running, running.nextNode("review", Map.of()),
                running.progress(WorkflowNodeStatus.COMPLETED, null)));
        assertThrows(IllegalArgumentException.class, () -> store.completeWorkflowAndRecordNodeEvent(
                identity, "run-1", running, waiting.nextNode(WorkflowGraph.END, Map.of()).withHumanQuestion(waiting.pendingQuestion(), Map.of()),
                running.progress(WorkflowNodeStatus.COMPLETED, null)));

        assertThrows(IllegalArgumentException.class, () -> store.abortRunWithoutCheckpoint(
                cursor, ConversationRunStatus.RUNNING, "invalid", null));
        assertThrows(IllegalArgumentException.class, () -> store.abortRunWithoutCheckpoint(
                cursor, ConversationRunStatus.COMPLETED, "invalid", null));
    }
}
