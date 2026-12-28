package com.dataagent.runtime.workflow;

import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.QuestionReply;
import com.dataagent.model.chat.UserAnswer;
import com.dataagent.model.workflow.WorkflowSnapshot;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.UserMessage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkflowNodeContextTest {

    @Test
    void stoppedContextRecordsStopCodeWithoutBusinessDataPollution() {
        WorkflowGraph graph = new WorkflowGraph("dbt-modeling", 1);
        graph.addActionNode("plan", context -> context.markStopped("ODS_SOURCE_REQUIRED"));
        graph.addEdge(WorkflowGraph.START, "plan");
        graph.addEdge("plan", WorkflowGraph.END);
        WorkflowNodeContext context = new WorkflowNodeContext(graph.start(Map.of()), null);
        context.markStopped("ODS_SOURCE_REQUIRED");
        assertTrue(context.isStopped());
        assertEquals("ODS_SOURCE_REQUIRED", context.stopCode());
        assertFalse(context.businessData().containsKey("plan"));
    }

    @Test
    void revisitStartsWithoutOldExecution() {
        WorkflowGraph graph = new WorkflowGraph("test", 1);
        graph.addActionNode("review", context -> context.businessData().put("spec", "保留"));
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

    @Test
    void humanNodeGeneratesQuestionOnceAndConsumesAnswerOnResumeWithoutReplay() {
        AtomicInteger questionBuildCount = new AtomicInteger();
        WorkflowGraph graph = new WorkflowGraph("test", 1);
        PendingQuestion original = new PendingQuestion("first", "Continue?", List.of());
        graph.addHumanNode("review", context -> {
            questionBuildCount.incrementAndGet();
            return original;
        }, (context, answer) -> {
            assertEquals(original, context.pendingQuestion());
            context.businessData().put("chosen", answer.answerText());
        });
        graph.addEdge(WorkflowGraph.START, "review");
        graph.addEdge("review", WorkflowGraph.END);

        WorkflowSnapshot initial = graph.start(Map.of());
        WorkflowSnapshot paused = graph.step(initial, null);
        assertEquals(1, questionBuildCount.get());
        assertEquals("review", paused.nodeId());
        assertEquals(original, paused.pendingQuestion());

        UserAnswer answer = new UserAnswer(new QuestionReply("first", null), "yes", "2026-12-10T00:00:00Z");
        WorkflowSnapshot finished = graph.step(paused.withAnswer(answer), null);
        assertEquals(1, questionBuildCount.get());
        assertEquals(WorkflowGraph.END, finished.nodeId());
        assertNull(finished.pendingQuestion());
        assertNull(finished.answer());
        assertEquals("yes", finished.businessData().get("chosen"));
    }

    @Test
    void humanNodeStrictOptionsRejectFreeTextAndAcceptListedChoice() {
        PendingQuestion strict = new PendingQuestion("confirm-1", "是否继续？", List.of("是", "否"), null, List.of(), false);
        WorkflowGraph graph = new WorkflowGraph("test", 1);
        graph.addHumanNode("confirm", context -> strict, (context, answer) -> context.businessData().put("ans", answer.answerText()));
        graph.addEdge(WorkflowGraph.START, "confirm");
        graph.addEdge("confirm", WorkflowGraph.END);

        WorkflowSnapshot paused = graph.step(graph.start(Map.of()), null);
        UserAnswer freeText = new UserAnswer(new QuestionReply("confirm-1", null), "随便输入", "2026-12-11T00:00:00Z");
        assertThrows(IllegalStateException.class, () -> graph.step(paused.withAnswer(freeText), null));

        UserAnswer validChoice = new UserAnswer(new QuestionReply("confirm-1", null), "是", "2026-12-11T00:00:01Z");
        WorkflowSnapshot finished = graph.step(paused.withAnswer(validChoice), null);
        assertEquals("是", finished.businessData().get("ans"));
    }
}
