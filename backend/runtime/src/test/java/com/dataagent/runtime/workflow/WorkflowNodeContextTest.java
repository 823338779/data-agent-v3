package com.dataagent.runtime.workflow;

import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.QuestionReply;
import com.dataagent.model.chat.UserAnswer;
import com.dataagent.model.exception.WorkflowPausedException;
import com.dataagent.model.workflow.WorkflowSnapshot;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import org.springframework.ai.chat.messages.UserMessage;
import static org.junit.jupiter.api.Assertions.*;

class WorkflowNodeContextTest {
    @Test void stoppedNodeDoesNotInferModelText() {
        WorkflowGraph graph = new WorkflowGraph("dbt-modeling", 1);
        graph.addNode("plan", context -> {});
        graph.addEdge(WorkflowGraph.START, "plan");
        graph.addEdge("plan", WorkflowGraph.END);
        WorkflowNodeContext context = new WorkflowNodeContext(graph.start(Map.of()), null);
        context.businessData().put("odsStopCode", "ODS_SOURCE_REQUIRED");
        assertTrue(context.stoppedForOds());
        assertFalse(context.businessData().containsKey("plan"));
    }

    @Test void revisitStartsWithoutOldExecution() {
        WorkflowGraph graph = new WorkflowGraph("test", 1);
        graph.addNode("review", context -> context.businessData().put("spec", "保留"));
        graph.addEdge(WorkflowGraph.START, "review");
        graph.addEdge("review", "review");
        WorkflowSnapshot previous = graph.start(Map.of());
        previous.nodeState().setAgentIteration(100);
        previous.nodeState().appendMessage(new UserMessage("旧消息"));

        WorkflowSnapshot next = graph.step(previous, null);

        assertEquals(previous.instanceId(), next.instanceId());
        assertEquals(previous.instanceVersion(), next.instanceVersion());
        assertNotEquals(previous.nodeVisitId(), next.nodeVisitId());
        assertEquals(0, next.nodeState().getAgentIteration());
        assertTrue(next.nodeState().messages().isEmpty());
        assertEquals("保留", next.businessData().get("spec"));
        assertTrue(previous.businessData().isEmpty());
    }

    @Test void humanQuestionSurvivesPauseAndIsClearedAfterConsumption() {
        WorkflowSnapshot initial = WorkflowSnapshot.start("test", 1, "review", Map.of());
        WorkflowNodeContext firstVisit = new WorkflowNodeContext(initial, null);
        PendingQuestion original = new PendingQuestion("first", "Continue?", List.of());
        assertThrows(WorkflowPausedException.class, () -> firstVisit.askHuman(original));
        assertEquals(original, firstVisit.snapshot().pendingQuestion());

        UserAnswer answer = new UserAnswer(new QuestionReply("first", null), "yes", "2026-12-10T00:00:00Z");
        WorkflowNodeContext resumed = new WorkflowNodeContext(firstVisit.snapshot().withAnswer(answer), null);
        PendingQuestion regenerated = new PendingQuestion("replacement", "Regenerated?", List.of());
        assertEquals(answer, resumed.askHuman(regenerated));
        assertNull(resumed.pendingQuestion());
        assertNull(resumed.snapshot().answer());

        PendingQuestion next = new PendingQuestion("next", "Another question?", List.of());
        assertThrows(WorkflowPausedException.class, () -> resumed.askHuman(next));
        assertEquals(next, resumed.snapshot().pendingQuestion());
    }

    @Test void strictOptionsRejectFreeTextAndAcceptListedChoice() {
        WorkflowSnapshot initial = WorkflowSnapshot.start("test", 1, "confirm", Map.of());
        WorkflowNodeContext firstVisit = new WorkflowNodeContext(initial, null);
        PendingQuestion strict = new PendingQuestion("confirm-1", "是否继续？", List.of("是", "否"), null, List.of(), false);
        assertThrows(WorkflowPausedException.class, () -> firstVisit.askHuman(strict));

        UserAnswer freeText = new UserAnswer(new QuestionReply("confirm-1", null), "随便输入", "2026-12-11T00:00:00Z");
        WorkflowNodeContext rejected = new WorkflowNodeContext(firstVisit.snapshot().withAnswer(freeText), null);
        assertThrows(IllegalStateException.class, () -> rejected.askHuman(strict));

        UserAnswer validChoice = new UserAnswer(new QuestionReply("confirm-1", null), "是", "2026-12-11T00:00:01Z");
        WorkflowNodeContext accepted = new WorkflowNodeContext(firstVisit.snapshot().withAnswer(validChoice), null);
        assertEquals(validChoice, accepted.askHuman(strict));
    }
}
