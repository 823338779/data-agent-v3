package com.dataagent.app.agent;

import com.dataagent.app.PostgresSaver;
import com.dataagent.app.workflow.WorkflowChatRuntime;
import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AgentEvent;
import com.dataagent.model.agent.AgentEventTypeEnum;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.QuestionReply;
import com.dataagent.model.persistence.CheckpointState;
import com.dataagent.model.persistence.RunStartContext;
import com.dataagent.model.workflow.WorkflowBinding;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.model.workflow.WorkflowSnapshot.*;
import com.dataagent.runtime.agent.ReactAgent;
import com.dataagent.runtime.workflow.AbstractWorkflowGraph;
import com.dataagent.runtime.workflow.WorkflowGraph;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.Prompt;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class WorkflowResumeScopeTest {
    @Test
    void scopeFailureReturnsTheClaimedWorkflowToWaitingInsteadOfEndingIt() {
        PostgresSaver saver = mock(PostgresSaver.class);
        ChatModel model = mock(ChatModel.class);
        AccountIdentity user = new AccountIdentity(UUID.randomUUID());
        QuestionReply reply = new QuestionReply("interrupt", "q");
        AssistantMessage batch = AssistantMessage.builder().toolCalls(List.of(
                new AssistantMessage.ToolCall("q", "function", "ask_user", "{}"),
                new AssistantMessage.ToolCall("read", "function", "read", "{}"))).build();
        WorkflowSnapshot pending = new WorkflowSnapshot("test", 1, "node", "visit", Map.of("draft", "unchanged"),
                new ReactFrame("visit", "agent", List.of(batch), 1),
                new Pending(WaitKind.REACT_TOOL, "agent", new PendingQuestion("interrupt", "q", "which?", List.of())),
                new Answer(reply, "answer", "now"));
        WorkflowBinding binding = new WorkflowBinding("instance", 2, pending);
        when(saver.begin(eq(user), eq("session"), any(UserMessage.class), eq(reply)))
                .thenReturn(new RunStartContext("run2", CheckpointState.empty(), true, binding));
        AbstractWorkflowGraph definition = new AbstractWorkflowGraph("test", 1, "test workflow") {
            protected void configure(WorkflowGraph graph, Supplier<ReactAgent.Builder> agents) {
                ReactAgent agent = agents.get().name("agent").build();
                graph.addNode("node", state -> {
                    state.data().put("input", "request");
                    agent.asNode().accept(state);
                    state.data().put("result", state.data().get("output"));
                });
                graph.addEdge(WorkflowGraph.START, "node");
                graph.addEdge("node", WorkflowGraph.END);
            }
        };
        WorkflowChatRuntime runtime = new WorkflowChatRuntime(saver, List.of(definition),
                () -> new ReactAgent.Builder().model(model).saver(saver), List.of());

        AgentEvent result = runtime.stream(user, "session", "answer", reply, Map.of(), Runnable::run)
                .blockLast(Duration.ofSeconds(10));

        assertThat(result.getType()).isEqualTo(AgentEventTypeEnum.ERROR);
        assertThat(result.getText()).contains("新建会话");
        verify(saver).rejectWorkflowResume(user, "run2", binding, result.getText());
        verify(saver, never()).finishIncomplete(any(), anyString(), any(), anyString(), anyInt(), anyInt(), any());
        verify(saver, never()).advanceWorkflow(any(), anyString(), any(), any());
        verify(model, never()).stream(any(Prompt.class));
        assertThat(binding.snapshot()).isEqualTo(pending);
    }
}
