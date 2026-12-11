package com.dataagent.runtime.workflow;

import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.QuestionReply;
import com.dataagent.model.exception.WorkflowPausedException;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.model.workflow.WorkflowSnapshot.WorkflowUserAnswer;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class WorkflowNodeContextTest {
    @Test void humanQuestionSurvivesPauseAndIsClearedAfterConsumption() {
        WorkflowSnapshot initial = WorkflowSnapshot.start("test", 1, "review", Map.of());
        WorkflowNodeContext firstVisit = new WorkflowNodeContext(initial, Map.of());
        PendingQuestion original = new PendingQuestion("first", "Continue?", List.of());
        assertThrows(WorkflowPausedException.class, () -> firstVisit.askHuman(original));
        assertEquals(original, firstVisit.waiting().pendingQuestion());

        WorkflowUserAnswer answer = new WorkflowUserAnswer(new QuestionReply("first", null), "yes", "2026-12-10T00:00:00Z");
        WorkflowNodeContext resumed = new WorkflowNodeContext(firstVisit.waiting().withAnswer(answer), Map.of());
        PendingQuestion regenerated = new PendingQuestion("replacement", "Regenerated?", List.of());
        assertEquals(answer, resumed.askHuman(regenerated));
        assertNull(resumed.pendingQuestion());
        assertNull(resumed.waiting().answer());

        PendingQuestion next = new PendingQuestion("next", "Another question?", List.of());
        assertThrows(WorkflowPausedException.class, () -> resumed.askHuman(next));
        assertEquals(next, resumed.waiting().pendingQuestion());
    }

    @Test void strictOptionsRejectFreeTextAndAcceptListedChoice() {
        WorkflowSnapshot initial = WorkflowSnapshot.start("test", 1, "confirm", Map.of());
        WorkflowNodeContext firstVisit = new WorkflowNodeContext(initial, Map.of());
        PendingQuestion strict = PendingQuestion.strictOptions("confirm-1", "是否继续？", List.of("是", "否"));
        assertThrows(WorkflowPausedException.class, () -> firstVisit.askHuman(strict));

        WorkflowUserAnswer freeText = new WorkflowUserAnswer(new QuestionReply("confirm-1", null), "随便输入", "2026-12-11T00:00:00Z");
        WorkflowNodeContext rejected = new WorkflowNodeContext(firstVisit.waiting().withAnswer(freeText), Map.of());
        assertThrows(IllegalStateException.class, () -> rejected.askHuman(strict));

        WorkflowUserAnswer validChoice = new WorkflowUserAnswer(new QuestionReply("confirm-1", null), "是", "2026-12-11T00:00:01Z");
        WorkflowNodeContext accepted = new WorkflowNodeContext(firstVisit.waiting().withAnswer(validChoice), Map.of());
        assertEquals(validChoice, accepted.askHuman(strict));
    }
}
