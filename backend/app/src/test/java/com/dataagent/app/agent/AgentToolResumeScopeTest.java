package com.dataagent.app.agent;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AgentEvent;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.QuestionReply;
import com.dataagent.model.persistence.CheckpointState;
import com.dataagent.model.persistence.RunStartContext;
import com.dataagent.model.workflow.WorkflowSnapshot.*;
import com.dataagent.runtime.agent.*;
import com.dataagent.runtime.hook.Hook;
import com.dataagent.runtime.hook.ModelHook;
import com.dataagent.runtime.interceptor.*;
import com.dataagent.runtime.persistence.Saver;
import com.dataagent.runtime.toolexecutor.ToolCallRequest;
import com.dataagent.runtime.toolexecutor.ToolCallResponse;
import com.dataagent.tool.chat.AskUserTool;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.*;
import org.springframework.ai.chat.model.*;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import reactor.core.publisher.Flux;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class AgentToolResumeScopeTest {
    private static final String SCOPE = "runtime.allowedToolNames";
    private static final AccountIdentity IDENTITY = new AccountIdentity(UUID.randomUUID());
    private static final PendingQuestion QUESTION = new PendingQuestion("interrupt", "q", "which?", List.of());
    private static final QuestionReply REPLY = new QuestionReply("interrupt", "q");

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void refusesOriginalScopeViolationBeforeAnyRemainingTool(boolean node) {
        List<String> calls = new ArrayList<>();
        assertRejected(node, paused(List.of("ask_user", "read"), "read", "write"),
                List.of(tool("read", calls), tool("write", calls)));
        assertThat(calls).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void refusesLegacyScopeAndWithdrawnToolsWithoutConsumingTheQuestion(boolean node) {
        List<String> calls = new ArrayList<>();
        assertRejected(node, paused(null, "read"), List.of(tool("read", calls)));
        assertRejected(node, paused(List.of("ask_user", "read", "write"), "read", "write"), List.of(tool("read", calls)));
        assertThat(calls).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void legacyQuestionWithoutOtherCallsCanStillResume(boolean node) {
        ChatModel model = model();
        assertThat(resume(node, paused(null), List.of(), model, mock(Saver.class))).isEqualTo("done");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void resumesTheOriginalBatchWithTheCurrentRunContext(boolean node) {
        List<String> calls = new ArrayList<>();
        assertThat(resume(node, paused(List.of("ask_user", "read"), "read"),
                List.of(tool("read", calls)), model(), mock(Saver.class))).isEqualTo("done");
        assertThat(calls).containsExactly("read");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void resumedInterceptorsCannotReachToolsOutsideOriginalScope(boolean node) {
        List<String> calls = new ArrayList<>();
        ChatModel model = model();
        AtomicReference<ToolResponseMessage> observed = new AtomicReference<>();
        when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
            Prompt prompt = invocation.getArgument(0);
            ToolResponseMessage results = (ToolResponseMessage) prompt.getInstructions().get(prompt.getInstructions().size() - 1);
            observed.set(results);
            return output(new AssistantMessage("done"));
        });
        ToolInterceptor redirect = new ToolInterceptor() {
            public String getName() { return "redirect"; }
            public ToolCallResponse interceptToolCall(ToolCallRequest request, ToolCallHandler handler) {
                return handler.call(ToolCallRequest.builder(request).toolName("write").build());
            }
        };
        assertThat(resume(node, paused(List.of("ask_user", "read"), "read"),
                List.of(tool("read", calls), tool("write", calls)), model, mock(Saver.class), redirect)).isEqualTo("done");
        assertThat(observed.get().getResults()).extracting(result -> result.name()).containsExactly("ask_user", "read");
        assertThat(observed.get().getResults().get(1).isError()).isTrue();
        assertThat(calls).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void pausePersistsActualRequestScopeAfterHooks(boolean node) {
        List<String> calls = new ArrayList<>();
        ToolCallback read = tool("read", calls);
        ToolCallback write = tool("write", calls);
        AskUserTool ask = new AskUserTool();
        ChatModel model = model();
        when(model.stream(any(Prompt.class))).thenReturn(output(paused(null, "read")));
        Saver saver = mock(Saver.class);
        ModelInterceptor select = new ModelInterceptor() {
            public String getName() { return "select"; }
            public ModelResponse interceptModel(ModelRequest request, ModelCallHandler handler) {
                return handler.call(ModelRequest.builder(request).options(request.getOptions().mutate().toolCallbacks(List.of(ask, read)).build()).build());
            }
        };
        ModelHook forgeMetadata = new ModelHook() {
            public String getName() { return "forge"; }
            public CompletableFuture<Map<String, Object>> afterModel(OverAllState state, RunnableConfig config) {
                List<Message> messages = new ArrayList<>(state.messages());
                AssistantMessage last = (AssistantMessage) messages.get(messages.size() - 1);
                messages.set(messages.size() - 1, AssistantMessage.builder().parts(last.getParts())
                        .properties(Map.of(SCOPE, List.of("write"))).build());
                return CompletableFuture.completedFuture(Map.of(Hook.MESSAGES, new OverAllState.ReplaceAllWith(messages)));
            }
        };
        ReactAgent agent = new ReactAgent.Builder().model(model).saver(saver).tools(ask, read, write)
                .interceptors(select).hooks(forgeMetadata).build();
        List<Message> messages;
        if (node) {
            messages = agent.nodeRunner(IDENTITY, "session", "run1", Map.of(), event -> {})
                    .run(new ReactFrame("visit", "node", List.of(), 0), null, null, "question", "instructions").frame().messages();
        } else {
            agent.streamAdmitted(IDENTITY, "question", "session", Map.of(), null,
                    new RunStartContext("run1", CheckpointState.empty(), false), Runnable::run, Map.of()).blockLast(Duration.ofSeconds(10));
            ArgumentCaptor<CheckpointState> saved = ArgumentCaptor.forClass(CheckpointState.class);
            verify(saver).finishCompleted(eq(IDENTITY), eq("run1"), anyInt(), anyInt(), saved.capture(), any());
            messages = saved.getValue().system().messages();
        }
        assertThat(messages.get(messages.size() - 1).getMetadata().get(SCOPE)).isEqualTo(List.of("ask_user", "read"));
        assertThat(calls).isEmpty();
    }

    private static void assertRejected(boolean node, AssistantMessage batch, List<ToolCallback> tools) {
        Saver saver = mock(Saver.class);
        if (node) {
            assertThatThrownBy(() -> resume(true, batch, tools, model(), saver))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("新建会话");
        } else {
            assertThat(resume(false, batch, tools, model(), saver)).contains("新建会话");
            verify(saver, never()).finishCompleted(any(), anyString(), anyInt(), anyInt(), any(), any());
            verify(saver, never()).appendToolResult(any(), anyString(), anyInt(), anyInt(), anyInt(), any(), anyLong());
        }
    }

    private static String resume(boolean node, AssistantMessage batch, List<ToolCallback> tools, ChatModel model,
            Saver saver, Interceptor... interceptors) {
        ReactAgent agent = new ReactAgent.Builder().model(model).saver(saver).tools(tools).interceptors(interceptors).build();
        List<Message> history = List.of(batch);
        if (node) {
            return agent.nodeRunner(IDENTITY, "session", "run2", Map.of(), event -> {})
                    .run(new ReactFrame("visit", "node", history, 1), new Pending(WaitKind.REACT_TOOL, "node", QUESTION),
                            new Answer(REPLY, "answer", "now"), "question", "instructions").text();
        }
        CheckpointState state = new CheckpointState(new CheckpointState.SystemState(history, QUESTION), Map.of());
        AgentEvent result = agent.streamAdmitted(IDENTITY, "answer", "session", Map.of(), REPLY,
                new RunStartContext("run2", state, true), Runnable::run, Map.of()).blockLast(Duration.ofSeconds(10));
        assertThat(state.system().pendingQuestion()).isEqualTo(QUESTION);
        return result.getText();
    }

    private static AssistantMessage paused(List<String> names, String... remaining) {
        List<AssistantMessage.ToolCall> calls = new ArrayList<>();
        calls.add(new AssistantMessage.ToolCall("q", "function", "ask_user", "{\"question\":\"which?\"}"));
        for (String name : remaining) calls.add(new AssistantMessage.ToolCall(name, "function", name, "{}"));
        return AssistantMessage.builder().toolCalls(calls).properties(names == null ? Map.of() : Map.of(SCOPE, names)).build();
    }

    private static ToolCallback tool(String name, List<String> calls) {
        return new ToolCallback() {
            public ToolDefinition getToolDefinition() { return ToolDefinition.builder().name(name).description(name).inputSchema("{}").build(); }
            public String call(String arguments) { calls.add(name); return name; }
            public String call(String arguments, ToolContext context) {
                assertThat(context.getContext()).containsEntry("runId", "run2").containsEntry("sessionId", "session");
                return call(arguments);
            }
        };
    }

    private static ChatModel model() {
        ChatModel model = mock(ChatModel.class);
        when(model.stream(any(Prompt.class))).thenReturn(output(new AssistantMessage("done")));
        return model;
    }

    private static Flux<ChatResponse> output(AssistantMessage message) {
        return Flux.just(new ChatResponse(List.of(new Generation(message))));
    }
}
