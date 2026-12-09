package com.dataagent.app.agent;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AgentEvent;
import com.dataagent.model.agent.AgentEventTypeEnum;
import com.dataagent.model.agent.ToolCallOutcome;
import com.dataagent.model.agent.ToolCallRequestContext;
import com.dataagent.model.persistence.CheckpointState;
import com.dataagent.model.persistence.RunStartContext;
import com.dataagent.runtime.agent.ReactAgent;
import com.dataagent.runtime.persistence.Saver;
import com.dataagent.runtime.toolexecutor.AgentToolCallingManager;
import com.dataagent.runtime.toolexecutor.ToolCallLifecycleListener;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.chat.model.*;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.execution.ToolExecutionException;
import reactor.core.publisher.Flux;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class AgentToolIsolationTest {
    @Test
    void sharedManagerKeepsConcurrentAgentsToolsListenersProcessorsAndReceiptsSeparate() throws Exception {
        AgentToolCallingManager manager = new AgentToolCallingManager();
        CyclicBarrier barrier = new CyclicBarrier(2);
        Fixture first = new Fixture("first", manager, barrier);
        Fixture second = new Fixture("second", manager, barrier);
        CompletableFuture<List<AgentEvent>> firstRun = CompletableFuture.supplyAsync(first::run);
        CompletableFuture<List<AgentEvent>> secondRun = CompletableFuture.supplyAsync(second::run);
        first.verify(firstRun.get(15, TimeUnit.SECONDS));
        second.verify(secondRun.get(15, TimeUnit.SECONDS));
    }

    private static final class Fixture {
        private final String name;
        private final AccountIdentity user = new AccountIdentity(UUID.randomUUID());
        private final Saver saver = mock(Saver.class);
        private final List<String> notifications = new ArrayList<>();
        private final List<ToolResultPart> receipts = new ArrayList<>();
        private final ReactAgent agent;

        private Fixture(String name, AgentToolCallingManager manager, CyclicBarrier barrier) {
            this.name = name;
            ChatModel model = mock(ChatModel.class);
            when(model.stream(any(Prompt.class))).thenReturn(output(AssistantMessage.builder().toolCalls(List.of(
                    new AssistantMessage.ToolCall("call", "function", "write", "{}"))).build()), output(new AssistantMessage("done")));
            doAnswer(invocation -> { receipts.add(invocation.getArgument(5)); return null; })
                    .when(saver).appendToolResult(eq(user), eq(name + "-run"), anyInt(), anyInt(), anyInt(), any(), anyLong());
            ToolCallback tool = new ToolCallback() {
                public ToolDefinition getToolDefinition() { return ToolDefinition.builder().name("write").description(name).inputSchema("{}").build(); }
                public String call(String arguments) { throw new AssertionError("requires current context"); }
                public String call(String arguments, ToolContext context) {
                    assertThat(context.getContext()).containsEntry("runId", name + "-run")
                            .containsEntry("sessionId", name + "-session").containsEntry("agentName", name);
                    try { barrier.await(10, TimeUnit.SECONDS); }
                    catch (Exception failure) { throw new AssertionError(failure); }
                    throw new ToolExecutionException(getToolDefinition(), new IllegalStateException(name));
                }
            };
            ToolCallLifecycleListener listener = new ToolCallLifecycleListener() {
                public void afterToolCall(ToolCallRequestContext request, ToolContext context, ToolCallOutcome outcome) {
                    notifications.add(request.getRunId() + ":" + outcome.getStatus());
                }
            };
            agent = new ReactAgent.Builder().name(name).model(model).saver(saver).agentToolCallingManager(manager)
                    .tools(tool).toolCallListeners(listener).toolExecutionExceptionProcessor(failure -> name + ":" + failure.getCause().getMessage()).build();
        }

        private List<AgentEvent> run() {
            return agent.streamAdmitted(user, "question", name + "-session", Map.of(), null,
                    new RunStartContext(name + "-run", CheckpointState.empty(), false), Runnable::run, Map.of())
                    .collectList().block(Duration.ofSeconds(12));
        }

        private void verify(List<AgentEvent> events) {
            assertThat(events.get(events.size() - 1).getText()).isEqualTo("done");
            assertThat(events).filteredOn(event -> event.getType() == AgentEventTypeEnum.TOOL_COMPLETED)
                    .singleElement().satisfies(event -> assertThat(event.getSessionId()).isEqualTo(name + "-session"));
            assertThat(notifications).containsExactly(name + "-run:RECEIPT_COMMITTED");
            assertThat(receipts).singleElement().satisfies(receipt ->
                    assertThat(receipt.toToolResponse().responseData()).isEqualTo(name + ":" + name));
        }
    }

    private static Flux<ChatResponse> output(AssistantMessage message) {
        return Flux.just(new ChatResponse(List.of(new Generation(message))));
    }
}
