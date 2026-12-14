package com.dataagent.runtime.agent;

import com.dataagent.model.agent.AgentEvent;
import com.dataagent.model.agent.AgentEventType;
import com.dataagent.model.agent.AgentTerminalStatus;
import com.dataagent.runtime.helper.ConversationTranscript;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.messages.part.ToolResultPart;

import static org.junit.jupiter.api.Assertions.*;

class RunEventPublisherTest {

    @Test void planEventIsNotTerminal() {
        List<AgentEvent> events = new ArrayList<>();
        new RunEventPublisher("s", events::add).planUpdated(0, new com.dataagent.model.plan.ExecutionPlan(
                "p", "r", 1, "目标", com.dataagent.model.plan.PlanStatus.RUNNING, null, List.of()));
        assertNull(events.get(0).getTerminalStatus());
        assertEquals("p", events.get(0).getPlan().planId());
    }

    private final ToolCall call = new ToolCall("c1", "function", "echo", "{}");
    private final ToolResultPart receipt = ConversationTranscript.toolResult(call, "ok");

    @Test
    void publishesLifecycleAndModelEvents() {
        List<AgentEvent> events = new ArrayList<>();
        RunEventPublisher publisher = new RunEventPublisher("s", events::add);
        publisher.started();
        publisher.modelStarted(1);
        publisher.textDelta(1, "hi");
        publisher.modelCompleted(1, "hi");
        publisher.complete(1, "hi", null, null);
        publisher.iterationLimit(2);
        publisher.error(2, "boom");
        assertEquals(List.of(
                AgentEvent.started("s"), AgentEvent.modelStarted("s", 1), AgentEvent.textDelta("s", 1, "hi"),
                AgentEvent.modelCompleted("s", 1, "hi"),
                AgentEvent.completed("s", 1, "hi", AgentTerminalStatus.COMPLETED, null),
                AgentEvent.completed("s", 2, null, AgentTerminalStatus.ITERATION_LIMIT, null),
                AgentEvent.error("s", 2, "boom")), events);
    }

    @Test
    void publishesToolStartedCompletedAndSkippedEvents() {
        List<AgentEvent> events = new ArrayList<>();
        RunEventPublisher publisher = new RunEventPublisher("s", events::add);
        publisher.toolStarted(1, call);
        publisher.toolCommitted(1, call, receipt, 3L);
        publisher.toolCommitted(1, call, receipt.withAttributes(Map.of(ConversationTranscript.TOOL_SKIPPED, "true")), null);
        assertEquals(List.of(AgentEventType.TOOL_STARTED, AgentEventType.TOOL_COMPLETED, AgentEventType.TOOL_SKIPPED),
                events.stream().map(AgentEvent::getEventType).toList());
        assertEquals(receipt.toToolResponse().responseData(), events.get(1).getToolCall().getResultText());
        assertEquals(3L, events.get(1).getToolCall().getDurationMs());
    }

    @Test
    void swallowsRuntimeExceptionWhenPublishingToolEvents() {
        RunEventPublisher publisher = new RunEventPublisher("s", event -> { throw new IllegalStateException("test"); });
        assertDoesNotThrow(() -> publisher.toolStarted(1, call));
        assertDoesNotThrow(() -> publisher.toolCommitted(1, call, receipt, 0L));
    }
}
