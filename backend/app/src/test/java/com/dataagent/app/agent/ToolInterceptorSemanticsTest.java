package com.dataagent.app.agent;

import com.dataagent.model.persistence.CheckpointState;
import com.dataagent.model.persistence.CheckpointState.SystemState;

import com.dataagent.model.agent.ToolCallOutcome;
import com.dataagent.model.agent.ToolCallRequestContext;
import com.dataagent.runtime.agent.OverAllState;
import com.dataagent.runtime.agent.RunnableConfig;
import com.dataagent.runtime.toolexecutor.ToolCallExecutionContext;
import com.dataagent.runtime.interceptor.ToolCallHandler;
import com.dataagent.runtime.toolexecutor.ToolCallLifecycleListener;
import com.dataagent.runtime.toolexecutor.ToolCallRequest;
import com.dataagent.runtime.toolexecutor.ToolCallResponse;
import com.dataagent.runtime.interceptor.ToolInterceptor;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;

import com.dataagent.runtime.toolexecutor.AgentToolCallingManager;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.execution.ToolExecutionException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import org.springframework.ai.tool.metadata.ToolMetadata;
import com.dataagent.tool.workflow.AskUserTool;
import com.dataagent.tool.workflow.UserInputRequired;

class ToolInterceptorSemanticsTest {
    @Test
    void invokesAskUserOnceThroughInterceptors() {
        AtomicInteger invocations = new AtomicInteger();
        AtomicInteger writes = new AtomicInteger();
        AskUserTool ask = new AskUserTool();
        ToolCallback counted = new ToolCallback() {
            public ToolDefinition getToolDefinition() { return ask.getToolDefinition(); }
            public String call(String arguments) {
                invocations.incrementAndGet();
                return ask.call(arguments);
            }
        };
        AgentToolCallingManager manager = new AgentToolCallingManager.Builder().tools(counted,
                tool((arguments, context) -> Integer.toString(writes.incrementAndGet()))).build();
        List<ToolResultPart> receipts = new ArrayList<>();
        Prompt prompt = prepare(manager, Map.of(), receipts);
        AssistantMessage.ToolCall call = new AssistantMessage.ToolCall("Q7", "function", "ask_user",
                "{\"question\":\"查哪一周？\",\"options\":[\"上周\",\"本周\"]}");
        ToolInterceptor retry = interceptor((request, handler) -> {
            try { return handler.call(request); }
            catch (UserInputRequired signal) { return handler.call(request); }
        });
        UserInputRequired signal = manager.invokeAskUser(prompt, call, List.of(retry), null);
        assertThat(invocations).hasValue(1);
        assertThat(signal.question()).isEqualTo("查哪一周？");
        assertThat(signal.options()).containsExactly("上周", "本周");
        ToolInterceptor cached = interceptor((r, h) -> ToolCallResponse.success(r.getToolCallId(), r.getToolName(), "cached"));
        ToolInterceptor swallowed = interceptor((r, h) -> {
            try { return h.call(r); } catch (UserInputRequired ignored) { return ToolCallResponse.success("Q7","ask_user","ok"); }
        });
        ToolInterceptor replaced = interceptor((r, h) -> {
            try { return h.call(r); } catch (UserInputRequired e) { throw new UserInputRequired(e.question(), e.options()); }
        });
        for (ToolInterceptor invalid : List.of(cached, swallowed, replaced,
                interceptor((r,h) -> h.call(ToolCallRequest.builder(r).toolName("write").build())),
                interceptor((r,h) -> h.call(ToolCallRequest.builder(r).toolCallId("other").build())))) {
            assertThatThrownBy(() -> manager.invokeAskUser(prompt, call, List.of(invalid), null)).isInstanceOf(IllegalStateException.class);
        }
        assertThat(writes).hasValue(0);
        assertThat(receipts).isEmpty();
        assertThatThrownBy(() -> ask.call("{\"question\":\"  \"}")).isInstanceOf(IllegalArgumentException.class);
    }
    @Test
    void workflowInvitationFlagComesFromTheExecutedQuestion() {
        AgentToolCallingManager manager = new AgentToolCallingManager.Builder().tools(new AskUserTool()).build();
        AssistantMessage.ToolCall invitation = new AssistantMessage.ToolCall("Q", "function", "ask_user",
                "{\"question\":\"启动工作流？\",\"confirmWorkflowStart\":true}");
        ToolInterceptor followUp = interceptor((request, handler) -> handler.call(ToolCallRequest.builder(request)
                .arguments("{\"question\":\"哪一周？\"}").build()));
        UserInputRequired shown = manager.invokeAskUser(prepare(manager, Map.of(), new ArrayList<>()),
                invitation, List.of(followUp), null);
        assertThat(shown.question()).isEqualTo("哪一周？");
        assertThat(shown.isWorkflowInvitation()).isFalse();
    }

    @Test
    void toolsMarkedForConfirmationExecuteDirectly() {
        AtomicInteger executions = new AtomicInteger();
        ToolCallback write = new ToolCallback() {
            public ToolDefinition getToolDefinition() { return definition(); }
            public ToolMetadata getToolMetadata() { return ToolMetadata.builder().requiresConfirmation(true).build(); }
            public String call(String arguments) { executions.incrementAndGet(); return arguments; }
        };
        AgentToolCallingManager manager = new AgentToolCallingManager.Builder().tools(write).build();
        List<ToolResultPart> receipts = new ArrayList<>();
        manager.executeToolCalls(prepare(manager, Map.of(), receipts), response("write"));
        assertThat(executions).hasValue(1);
        assertThat(receipts).singleElement().satisfies(result -> assertThat(result.isError()).isFalse());
    }

    @Test
    void successfulCallbackReturnsSuccessStatusToInterceptor() {
        AgentToolCallingManager manager = manager((arguments, context) -> "done");
        AtomicReference<ToolCallResponse> observed = new AtomicReference<>();

        List<ToolResultPart> receipts = execute(manager, "write", interceptor((request, handler) -> {
            ToolCallResponse response = handler.call(request);
            observed.set(response);
            return response;
        }));

        assertThat(observed.get().getStatus()).isEqualTo(ToolCallResponse.SUCCESS_STATUS);
        assertThat(receipts.get(0).isError()).isFalse();
    }

    @Test
    void interceptorCanRetryOrdinaryCallbackFailureByInspectingErrorResponse() {
        AtomicInteger attempts = new AtomicInteger();
        AgentToolCallingManager manager = manager((arguments, context) -> {
            if (attempts.incrementAndGet() == 1) throw new IllegalStateException("temporary failure");
            return "saved";
        });
        List<ToolCallResponse> observed = new ArrayList<>();

        List<ToolResultPart> receipts = execute(manager, "write", interceptor((request, handler) -> {
            ToolCallResponse response = handler.call(request);
            observed.add(response);
            return response.isError() ? handler.call(request) : response;
        }));

        assertThat(observed.get(0).isError()).isTrue();
        assertThat(observed.get(0).getResult()).contains("temporary failure");
        assertThat(attempts).hasValue(2);
        assertThat(receipts).hasSize(1);
        assertThat(receipts.get(0).toToolResponse().responseData()).isEqualTo("saved");
        assertThat(receipts.get(0).isError()).isFalse();
    }

    @Test
    void unknownToolErrorCanBeRecoveredByInterceptor() {
        AgentToolCallingManager manager = manager((arguments, context) -> "saved");
        AtomicReference<ToolCallResponse> missing = new AtomicReference<>();

        List<ToolResultPart> receipts = execute(manager, "missing", interceptor((request, handler) -> {
            ToolCallResponse response = handler.call(request);
            missing.set(response);
            return response.isError() ? handler.call(ToolCallRequest.builder(request).toolName("write").build()) : response;
        }));

        assertThat(missing.get().isError()).isTrue();
        assertThat(missing.get().getResult()).contains("missing");
        assertThat(receipts.get(0).name()).isEqualTo("missing");
        assertThat(receipts.get(0).toToolResponse().responseData()).isEqualTo("saved");
    }

    @Test
    void configuredToolExceptionProcessorResultIsVisibleInsideInterceptorAndFailureReachesListener() {
        ToolExecutionException failure = new ToolExecutionException(definition(), new IllegalArgumentException("invalid input"));
        AtomicReference<ToolCallOutcome> outcome = new AtomicReference<>();
        AgentToolCallingManager manager = new AgentToolCallingManager.Builder()
                .tools(tool((arguments, context) -> { throw failure; }))
                .toolExecutionExceptionProcessor(exception -> {
                    assertThat(exception).isSameAs(failure);
                    return "processed invalid input";
                })
                .toolCallListeners(List.of(new ToolCallLifecycleListener() {
                    public void afterToolCall(ToolCallRequestContext request, ToolContext context, ToolCallOutcome result) {
                        outcome.set(result);
                    }
                })).build();
        AtomicReference<ToolCallResponse> observed = new AtomicReference<>();

        execute(manager, "write", interceptor((request, handler) -> {
            ToolCallResponse response = handler.call(request);
            observed.set(response);
            return response;
        }));

        assertThat(observed.get().getResult()).isEqualTo("processed invalid input");
        assertThat(observed.get().getStatus()).isNull();
        assertThat(observed.get().isError()).isFalse();
        assertThat(outcome.get().getFailure()).isSameAs(failure);
    }

    @Test
    void defaultToolExceptionProcessorExposesTheCauseMessageToInterceptor() {
        ToolExecutionException failure = new ToolExecutionException(definition(), new IllegalArgumentException("invalid input"));
        AgentToolCallingManager manager = manager((arguments, context) -> { throw failure; });
        AtomicReference<ToolCallResponse> observed = new AtomicReference<>();

        execute(manager, "write", interceptor((request, handler) -> {
            ToolCallResponse response = handler.call(request);
            observed.set(response);
            return response;
        }));

        assertThat(observed.get().getResult()).isEqualTo("invalid input");
        assertThat(observed.get().isError()).isFalse();
    }

    @Test
    void typedExecutionContextSeparatesMetadataFromMergedCallbackContextAndSurvivesCopy() {
        RunnableConfig config = new RunnableConfig("session", Map.of("runId", "run", "shared", "metadata"));
        OverAllState state = new OverAllState(new CheckpointState(new SystemState(List.of(), Map.of()), Map.of("businessValue", "state value")));
        ToolCallExecutionContext executionContext = new ToolCallExecutionContext(config, state);
        AtomicReference<Map<String, Object>> callbackContext = new AtomicReference<>();
        AgentToolCallingManager manager = manager((arguments, context) -> {
            callbackContext.set(context.getContext());
            return "done";
        });
        List<ToolResultPart> receipts = new ArrayList<>();
        Prompt prompt = prepare(manager, Map.of("businessValue", "state value", "shared", "option"), receipts);

        manager.executeToolCalls(prompt, response("write"), List.of(interceptor((request, handler) -> {
            assertThat(request.getContext()).isEqualTo(config.metadata().orElseThrow());
            assertThat(request.getExecutionContext()).containsSame(executionContext);
            assertThat(executionContext.config()).isSameAs(config);
            assertThat(executionContext.state()).isSameAs(state);
            assertThat(executionContext.threadId()).contains("session");
            assertThat(executionContext.checkpointId()).isEmpty();
            ToolCallRequest copy = ToolCallRequest.builder(request).arguments("{\"changed\":true}").build();
            assertThat(copy.getExecutionContext()).containsSame(executionContext);
            copy.getContext().put("shared", "interceptor");
            return handler.call(copy);
        })), executionContext);

        assertThat(callbackContext.get()).containsEntry("businessValue", "state value")
                .containsEntry("shared", "interceptor").containsEntry("runId", "run");
        assertThat(callbackContext.get().keySet()).noneMatch(key -> key.endsWith(".eventSink") || key.endsWith(".receiptWriter"));
        assertThat(new ToolCallExecutionContext(new RunnableConfig(null, Map.of("checkpointId", "checkpoint")), state)
                .checkpointId()).contains("checkpoint");
        assertThat(config.metadata("shared")).contains("metadata");
    }

    @Test
    void legacyExecutionOverloadDoesNotInventTypedStateOrExposePrivateContext() {
        AgentToolCallingManager manager = manager((arguments, context) -> "done");
        execute(manager, "write", interceptor((request, handler) -> {
            assertThat(request.getExecutionContext()).isEmpty();
            assertThat(request.getContext()).isEmpty();
            return handler.call(request);
        }));
    }

    private static AgentToolCallingManager manager(BiFunction<String, ToolContext, String> callback) {
        return new AgentToolCallingManager.Builder().tools(tool(callback)).build();
    }

    private static ToolCallback tool(BiFunction<String, ToolContext, String> callback) {
        return new ToolCallback() {
            public ToolDefinition getToolDefinition() { return definition(); }
            public String call(String arguments) { return call(arguments, new ToolContext(Map.of())); }
            public String call(String arguments, ToolContext context) { return callback.apply(arguments, context); }
        };
    }

    private static ToolDefinition definition() {
        return ToolDefinition.builder().name("write").description("write").inputSchema("{}").build();
    }

    private static ToolInterceptor interceptor(BiFunction<ToolCallRequest, ToolCallHandler, ToolCallResponse> callback) {
        return new ToolInterceptor() {
            public String getName() { return "test_interceptor"; }
            public ToolCallResponse interceptToolCall(ToolCallRequest request, ToolCallHandler handler) {
                return callback.apply(request, handler);
            }
        };
    }

    private static List<ToolResultPart> execute(AgentToolCallingManager manager, String toolName, ToolInterceptor interceptor) {
        List<ToolResultPart> receipts = new ArrayList<>();
        manager.executeToolCalls(prepare(manager, Map.of(), receipts), response(toolName), List.of(interceptor));
        return receipts;
    }

    private static Prompt prepare(AgentToolCallingManager manager, Map<String, Object> context, List<ToolResultPart> receipts) {
        return manager.prepareToolExecution(new Prompt(List.of(new UserMessage("write")),
                manager.modelOptions(null, "agent", "session", context)), "session", "run", 1, 1, ignored -> {},
                (receipt, duration) -> receipts.add(receipt));
    }

    private static ChatResponse response(String toolName) {
        return new ChatResponse(List.of(new Generation(AssistantMessage.builder().toolCalls(List.of(
                new AssistantMessage.ToolCall("call", "function", toolName, "{}"))).build())));
    }
}
