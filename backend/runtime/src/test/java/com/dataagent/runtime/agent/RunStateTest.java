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
    void enterWorkflowCopiesChatStateOnlyOnFirstHandoff() {
        AgentState original = new AgentState(List.of(new UserMessage("初始")));
        RunState state = state(original);
        WorkflowSnapshot first = WorkflowSnapshot.start("demo", 1, "first", Map.of());
        state.enterWorkflow(first, 4, 2);
        assertTrue(state.inWorkflow());
        assertEquals(4, state.nextSequence());
        assertEquals(2, state.modelIteration());
        AgentState copied = state.chatState();
        assertNotSame(original, copied);
        copied.appendMessage(new UserMessage("新文本"));
        assertEquals(1, original.messages().size());

        WorkflowSnapshot second = first.withVersion(1);
        state.enterWorkflow(second, 1, 1);
        assertSame(copied, state.chatState());
        assertEquals(1, state.nextSequence());
        assertEquals(1, state.modelIteration());
        WorkflowSnapshot advanced = second.withVersion(2);
        state.advanceWorkflow(advanced);
        assertSame(advanced, state.workflow());
    }

    private RunState state(AgentState chat) {
        return new RunState(new AccountIdentity(UUID.randomUUID()), "s", "r1", Map.of(), chat, null);
    }
}
