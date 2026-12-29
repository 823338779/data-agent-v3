package com.dataagent.app;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.PendingToolBatch;
import com.dataagent.model.tool.ToolBatchOrigin;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.persistence.service.WorkflowInstancePersistenceService;
import com.dataagent.runtime.persistence.ConversationStore;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import com.dataagent.model.agent.AcceptedRun;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PostgresConversationStoreContractTest {

    @Test
    void workflowStoreExposesNonLockingFindWaitingAndMarksOnlyRunningIncomplete() throws NoSuchMethodException {
        Method findWaiting = WorkflowInstancePersistenceService.class.getMethod("findWaiting", UUID.class, String.class);
        assertNotNull(findWaiting);
        assertEquals(List.of("RUNNING"), WorkflowInstancePersistenceService.INCOMPLETE_TARGET_STATUSES);
        assertTrue(Arrays.stream(ConversationStore.class.getMethods())
                .noneMatch(method -> "pauseWorkflow".equals(method.getName())));
    }

    @Test
    void historyViewUsesRepeatableReadOnlyTransaction() throws NoSuchMethodException {
        Method historyView = PostgresConversationStore.class.getMethod(
                "getConversationHistoryView", AccountIdentity.class, String.class);
        Transactional transactional = historyView.getAnnotation(Transactional.class);
        assertNotNull(transactional);
        assertTrue(transactional.readOnly());
        assertEquals(Isolation.REPEATABLE_READ, transactional.isolation());
    }

    @Test
    void matchesWaitingWorkflowRequiresMatchingQuestionIdAsWellAsInstanceId() {
        WorkflowSnapshot snapshot = WorkflowSnapshot.start("dbt-modeling", 1, "review", Map.of())
                .withHumanQuestion(new PendingQuestion("review-2", "第二次审阅", List.of()), Map.of());
        PendingToolBatch staleBatch = new PendingToolBatch(
                new PendingQuestion("review-1", "第一次审阅", List.of()),
                List.of(), List.of("startWorkFlow"), new ToolBatchOrigin("r1", 1), snapshot.instanceId());
        PendingToolBatch matchingBatch = new PendingToolBatch(
                new PendingQuestion("review-2", "第二次审阅", List.of()),
                List.of(), List.of("startWorkFlow"), new ToolBatchOrigin("r1", 1), snapshot.instanceId());

        assertFalse(PostgresConversationStore.matchesWaitingWorkflow(staleBatch, snapshot));
        assertTrue(PostgresConversationStore.matchesWaitingWorkflow(matchingBatch, snapshot));
        assertFalse(PostgresConversationStore.matchesWaitingWorkflow(matchingBatch, null));
    }

    @Test
    void beginReturnsAcceptedRunWithoutRequiringEventConsumer() {
        List<Method> beginMethods = Arrays.stream(PostgresConversationStore.class.getMethods())
                .filter(method -> method.getName().equals("begin"))
                .toList();
        assertFalse(beginMethods.isEmpty());
        for (Method method : beginMethods) {
            assertEquals(AcceptedRun.class, method.getReturnType());
            assertTrue(Arrays.stream(method.getParameterTypes()).noneMatch(Consumer.class::equals));
        }
    }
}
