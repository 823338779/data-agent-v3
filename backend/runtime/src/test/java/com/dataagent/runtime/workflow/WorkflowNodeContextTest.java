package com.dataagent.runtime.workflow;

import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.QuestionReply;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.model.workflow.WorkflowSnapshot.WorkflowUserAnswer;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class WorkflowNodeContextTest {
    @Test void humanQuestionSurvivesPauseAndIsClearedAfterConsumption() {
        WorkflowSnapshot initial = WorkflowSnapshot.start("test", 1, "review", Map.of());
        WorkflowNodeContext firstVisit = new WorkflowNodeContext(initial, Map.of(), null);
        PendingQuestion original = new PendingQuestion("first", "Continue?", List.of());
        assertThrows(WorkflowNodeContext.WorkflowPausedException.class, () -> firstVisit.askHuman(original));
        assertEquals(original, firstVisit.waiting().pendingQuestion());

        WorkflowUserAnswer answer = new WorkflowUserAnswer(new QuestionReply("first", null), "yes", "2026-12-10T00:00:00Z");
        WorkflowNodeContext resumed = new WorkflowNodeContext(firstVisit.waiting().withAnswer(answer), Map.of(), null);
        PendingQuestion regenerated = new PendingQuestion("replacement", "Regenerated?", List.of());
        assertEquals(answer, resumed.askHuman(regenerated));
        assertNull(resumed.pendingQuestion());
        assertNull(resumed.waiting().answer());

        PendingQuestion next = new PendingQuestion("next", "Another question?", List.of());
        assertThrows(WorkflowNodeContext.WorkflowPausedException.class, () -> resumed.askHuman(next));
        assertEquals(next, resumed.waiting().pendingQuestion());
    }
}
