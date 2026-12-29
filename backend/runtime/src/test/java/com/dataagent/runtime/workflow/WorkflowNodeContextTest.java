package com.dataagent.runtime.workflow;

import com.dataagent.model.agent.AgentLoopState;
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
    void stoppedContextRecordsStopCodeAndIsolatesVariablesWithoutRunExecution() {
        WorkflowSnapshot started = WorkflowSnapshot.start("dbt-modeling", 1, "plan", Map.of("k", "original"));
        WorkflowNodeContext context = new WorkflowNodeContext(started, Map.of("env", "prod"), null);
        context.markStopped("ODS_SOURCE_REQUIRED");
        context.variables().put("k", "mutated");

        assertTrue(context.isStopped());
        assertEquals("ODS_SOURCE_REQUIRED", context.stopCode());
        assertEquals("prod", context.toolContext().get("env"));
        assertEquals("original", started.variables().get("k"));
        assertFalse(context.variables().containsKey("plan"));
    }

    @Test
    void revisitStartsWithoutOldPausedAgent() {
        WorkflowGraph graph = new WorkflowGraph("test", 1);
        graph.addActionNode("review", context -> context.variables().put("spec", "保留"));
        graph.addEdge(WorkflowGraph.START, "review");
        graph.addEdge("review", "review");
        AgentLoopState oldAgent = new AgentLoopState(List.of(new UserMessage("旧消息")));
        oldAgent.setLoopIteration(100);
        WorkflowSnapshot previous = graph.start(Map.of()).withPausedAgent("planner", oldAgent, Map.of());

        WorkflowSnapshot next = graph.step(previous, null);

        assertEquals(previous.instanceId(), next.instanceId());
        assertEquals(previous.instanceVersion(), next.instanceVersion());
        assertNotEquals(previous.nodeVisitId(), next.nodeVisitId());
        assertNull(next.pausedAgent());
        assertEquals("保留", next.variables().get("spec"));
        assertTrue(previous.variables().isEmpty());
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
            context.variables().put("chosen", answer.answerText());
        });
        graph.addEdge(WorkflowGraph.START, "review");
        graph.addEdge("review", WorkflowGraph.END);

        WorkflowSnapshot initial = graph.start(Map.of());
        WorkflowSnapshot paused = graph.step(initial, null);
        assertEquals(1, questionBuildCount.get());
        assertEquals("review", paused.nodeId());
        assertNull(paused.pausedAgent());
        assertEquals(original, paused.pendingQuestion());

        UserAnswer answer = new UserAnswer(new QuestionReply("first", null), "yes", "2026-12-10T00:00:00Z");
        WorkflowSnapshot finished = graph.step(paused.withPendingAnswer(answer), null);
        assertEquals(1, questionBuildCount.get());
        assertEquals(WorkflowGraph.END, finished.nodeId());
        assertNull(finished.pendingQuestion());
        assertNull(finished.pendingAnswer());
        assertEquals("yes", finished.variables().get("chosen"));
    }

    @Test
    void humanNodeAcceptsFollowUpQuestionsAndQuickReplies() {
        PendingQuestion question = new PendingQuestion("confirm-1", "是否继续？", List.of("是", "否"));
        WorkflowGraph graph = new WorkflowGraph("test", 1);
        graph.addHumanNode("confirm", context -> question, (context, answer) -> context.variables().put("ans", answer.answerText()));
        graph.addEdge(WorkflowGraph.START, "confirm");
        graph.addEdge("confirm", WorkflowGraph.END);

        WorkflowSnapshot paused = graph.step(graph.start(Map.of()), null);
        UserAnswer freeText = new UserAnswer(new QuestionReply("confirm-1", null), "继续会改哪些文件？", "2026-12-11T00:00:00Z");
        assertEquals(freeText.answerText(), graph.step(paused.withPendingAnswer(freeText), null).variables().get("ans"));
        UserAnswer stale = new UserAnswer(new QuestionReply("old", null), "是", "2026-12-11T00:00:00Z");
        assertThrows(IllegalStateException.class, () -> graph.step(paused.withPendingAnswer(stale), null));

        UserAnswer validChoice = new UserAnswer(new QuestionReply("confirm-1", null), "是", "2026-12-11T00:00:01Z");
        WorkflowSnapshot finished = graph.step(paused.withPendingAnswer(validChoice), null);
        assertEquals("是", finished.variables().get("ans"));
    }
}
