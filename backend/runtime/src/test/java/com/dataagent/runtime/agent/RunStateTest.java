package com.dataagent.runtime.agent;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AgentState;
import com.dataagent.model.workflow.WorkflowSnapshot;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.UserMessage;

import static org.junit.jupiter.api.Assertions.*;

class RunStateTest {
    @Test
    void tracksCursorsAndPartialText() {
        RunState state = state(null);
        assertEquals(1, state.nextSequence());
        assertEquals(0, state.modelIteration());
        assertNull(state.partialAssistantMessage());
        assertEquals(1, state.nextModelIteration());
        assertEquals(1, state.modelIteration());
        state.advanceSequence();
        assertEquals(2, state.nextSequence());
        state.appendPartialText("你");
        state.appendPartialText("好");
        assertEquals("你好", state.partialAssistantMessage().getText());
        state.clearPartialText();
        assertNull(state.partialAssistantMessage());
    }

    @Test
    void claimedWorkflowDoesNotEnterWorkflowUntilDriven() {
        AgentState original = new AgentState(List.of(new UserMessage("初始")));
        WorkflowSnapshot claimed = WorkflowSnapshot.start("demo", 1, "first", Map.of());
        RunState state = new RunState(new AccountIdentity(UUID.randomUUID()), "s", "r1", Map.of(), original, claimed);
        assertFalse(state.inWorkflow());
        assertSame(claimed, state.requireClaimedWorkflow(claimed.instanceId()));

        state.enterWorkflow(claimed);
        assertTrue(state.inWorkflow());
        assertSame(original, state.chatState());
        WorkflowSnapshot advanced = claimed.withVersion(1);
        state.advanceWorkflow(advanced);
        assertSame(advanced, state.workflow());

        state.exitWorkflow();
        assertFalse(state.inWorkflow());
        assertNull(state.workflow());
    }

    private RunState state(AgentState chat) {
        return new RunState(new AccountIdentity(UUID.randomUUID()), "s", "r1", Map.of(), chat, null);
    }
}
