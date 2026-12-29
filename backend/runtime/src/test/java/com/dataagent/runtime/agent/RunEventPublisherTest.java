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

    private final ToolCall call = new ToolCall("c1", "function", "echo", "{}");
    private final ToolResultPart receipt = ConversationTranscript.toolResult(call, "ok");

    @Test
    void publishesLifecycleAndModelEventsFromBoundProgress() {
        List<AgentEvent> events = new ArrayList<>();
        RunProgress progress = new RunProgress();
        RunEventPublisher publisher = new RunEventPublisher("s", progress, events::add);
        publisher.started();
        progress.nextModelCall();
        publisher.modelStarted();
        publisher.textDelta("hi");
        publisher.modelCompleted("hi");
        publisher.complete("hi", null, null);
        progress.nextModelCall();
        publisher.iterationLimit();
        publisher.error("boom");
        assertEquals(List.of(
                AgentEvent.started("s"), AgentEvent.modelStarted("s", 1), AgentEvent.textDelta("s", 1, "hi"),
                AgentEvent.modelCompleted("s", 1, "hi"),
                AgentEvent.completed("s", 1, "hi", AgentTerminalStatus.COMPLETED, null),
                AgentEvent.completed("s", 2, null, AgentTerminalStatus.ITERATION_LIMIT, null),
                AgentEvent.error("s", 2, "boom")), events);
    }

    @Test
    void publishesToolStartedCompletedAndSkippedEventsKeepingCallModelIteration() {
        List<AgentEvent> events = new ArrayList<>();
        RunProgress progress = new RunProgress();
        progress.nextModelCall();
        RunEventPublisher publisher = new RunEventPublisher("s", progress, events::add);
        int callIteration = progress.modelCallCount();
        publisher.toolStarted(callIteration, call);
        progress.nextModelCall();
        publisher.toolCommitted(callIteration, call, receipt, 3L);
        publisher.toolCommitted(callIteration, call, receipt.withAttributes(Map.of(ConversationTranscript.TOOL_SKIPPED, "true")), null);
        assertEquals(List.of(AgentEventType.TOOL_STARTED, AgentEventType.TOOL_COMPLETED, AgentEventType.TOOL_SKIPPED),
                events.stream().map(AgentEvent::getEventType).toList());
        assertEquals(1, events.get(1).getModelIteration());
        assertEquals(1, events.get(2).getModelIteration());
        assertEquals(receipt.toToolResponse().responseData(), events.get(1).getToolCall().getResultText());
        assertEquals(3L, events.get(1).getToolCall().getDurationMs());
    }

    @Test
    void swallowsRuntimeExceptionWhenPublishingToolEvents() {
        RunEventPublisher publisher = new RunEventPublisher("s", new RunProgress(), event -> { throw new IllegalStateException("test"); });
        assertDoesNotThrow(() -> publisher.toolStarted(1, call));
        assertDoesNotThrow(() -> publisher.toolCommitted(1, call, receipt, 0L));
    }
}
