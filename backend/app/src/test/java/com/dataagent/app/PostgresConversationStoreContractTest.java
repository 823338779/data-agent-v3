package com.dataagent.app;

import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.PendingToolBatch;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.persistence.service.WorkflowInstanceStore;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PostgresConversationStoreContractTest {

    @Test
    void workflowStoreExposesNonLockingFindWaitingAndMarksBothRunningAndWaitingIncomplete() throws NoSuchMethodException {
        Method findWaiting = WorkflowInstanceStore.class.getMethod("findWaiting", UUID.class, String.class);
        assertNotNull(findWaiting);
        assertTrue(WorkflowInstanceStore.INCOMPLETE_TARGET_STATUSES.contains("RUNNING"));
        assertTrue(WorkflowInstanceStore.INCOMPLETE_TARGET_STATUSES.contains("WAITING"));
        assertFalse(WorkflowInstanceStore.INCOMPLETE_TARGET_STATUSES.contains("COMPLETED"));
    }

    @Test
    void matchesWaitingWorkflowRequiresMatchingQuestionIdAsWellAsInstanceId() {
        WorkflowSnapshot snapshot = WorkflowSnapshot.start("dbt-modeling", 1, "review", Map.of())
                .withDirectQuestion(new PendingQuestion("review-2", "第二次审阅", List.of()));
        PendingToolBatch staleBatch = new PendingToolBatch(
                new PendingQuestion("review-1", "第一次审阅", List.of()),
                List.of(), List.of("startWorkFlow"), "r1", 1, snapshot.instanceId());
        PendingToolBatch matchingBatch = new PendingToolBatch(
                new PendingQuestion("review-2", "第二次审阅", List.of()),
                List.of(), List.of("startWorkFlow"), "r1", 1, snapshot.instanceId());

        assertFalse(PostgresConversationStore.matchesWaitingWorkflow(staleBatch, snapshot));
        assertTrue(PostgresConversationStore.matchesWaitingWorkflow(matchingBatch, snapshot));
        assertFalse(PostgresConversationStore.matchesWaitingWorkflow(matchingBatch, null));
    }
}
