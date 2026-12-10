package com.dataagent.app.agent;

import com.dataagent.model.persistence.CheckpointState;
import com.dataagent.model.persistence.CheckpointState.SystemState;

import com.dataagent.model.agent.ToolCallOutcome;
import com.dataagent.model.agent.ToolCallRequestContext;
import com.dataagent.model.agent.AgentEvent;
import com.dataagent.model.agent.AgentEventTypeEnum;
import com.dataagent.runtime.helper.AgentRunHelper;
import com.dataagent.runtime.agent.OverAllState;
import com.dataagent.runtime.agent.RunnableConfig;
import com.dataagent.runtime.toolexecutor.ToolCallExecutionContext;
import com.dataagent.runtime.toolexecutor.ToolCallLifecycle;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.execution.DefaultToolExecutionExceptionProcessor;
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
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.execution.ToolExecutionException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import org.springframework.ai.tool.metadata.ToolMetadata;
import com.dataagent.tool.chat.AskUserTool;
import com.dataagent.tool.chat.UserInputRequired;

class ToolInterceptorSemanticsTest {
    private final AgentToolCallingManager manager = new AgentToolCallingManager();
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
        List<ToolCallback> tools = List.of(counted, tool((arguments, context) -> Integer.toString(writes.incrementAndGet())));
        List<ToolResultPart> receipts = new ArrayList<>();
        ToolCallingChatOptions options = toolOptions(tools, Map.of());
        AssistantMessage.ToolCall call = new AssistantMessage.ToolCall("Q7", "function", "ask_user",
                "{\"question\":\"查哪一周？\",\"options\":[\"上周\",\"本周\"]}");
        ToolInterceptor retry = interceptor((request, handler) -> {
            try { return handler.call(request); }
            catch (UserInputRequired signal) { return handler.call(request); }
        });
        AssistantMessage batch = AssistantMessage.builder().toolCalls(List.of(call)).build();
        UserInputRequired signal = (UserInputRequired) catchThrowableOfType(() ->
                manager.executeToolCalls(options, batch, List.of(retry), null, lifecycle(receipts)),
                AgentToolCallingManager.BatchControl.class).signal();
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
        for (ToolInterceptor wraps : List.of(swallowed, replaced)) {
            AgentToolCallingManager.BatchControl actual = catchThrowableOfType(() ->
                    manager.executeToolCalls(options, batch, List.of(wraps), null, lifecycle(receipts)),
                    AgentToolCallingManager.BatchControl.class);
            assertThat(((UserInputRequired) actual.signal()).question()).isEqualTo("查哪一周？");
        }
        assertThat(receipts).isEmpty();
        for (ToolInterceptor invalid : List.of(cached, interceptor((r,h) -> { throw new UserInputRequired("fake", List.of()); }),
                interceptor((r,h) -> h.call(ToolCallRequest.builder(r).toolName("write").build())),
                interceptor((r,h) -> h.call(ToolCallRequest.builder(r).toolCallId("other").build())))) {
            assertThat(manager.executeToolCalls(options, batch, List.of(invalid), null, lifecycle(receipts)).getResults())
                    .singleElement().satisfies(result -> assertThat(result.isError()).isTrue());
        }
        assertThat(writes).hasValue(0);
        assertThatThrownBy(() -> ask.call("{\"question\":\"  \"}")).isInstanceOf(IllegalArgumentException.class);
    }
    @Test
    void asksTheQuestionRewrittenByTheInterceptor() {
        List<ToolCallback> tools = List.of(new AskUserTool());
        AssistantMessage.ToolCall question = new AssistantMessage.ToolCall("Q", "function", "ask_user",
                "{\"question\":\"哪一天？\"}");
        ToolInterceptor followUp = interceptor((request, handler) -> handler.call(ToolCallRequest.builder(request)
                .arguments("{\"question\":\"哪一周？\"}").build()));
        UserInputRequired shown = (UserInputRequired) catchThrowableOfType(() ->
                manager.executeToolCalls(toolOptions(tools, Map.of()), AssistantMessage.builder().toolCalls(List.of(question)).build(),
                        List.of(followUp), null, lifecycle(new ArrayList<>())), AgentToolCallingManager.BatchControl.class).signal();
        assertThat(shown.question()).isEqualTo("哪一周？");
    }

    @Test
    void toolsMarkedForConfirmationExecuteDirectly() {
        AtomicInteger executions = new AtomicInteger();
        ToolCallback write = new ToolCallback() {
            public ToolDefinition getToolDefinition() { return definition(); }
            public ToolMetadata getToolMetadata() { return ToolMetadata.builder().requiresConfirmation(true).build(); }
            public String call(String arguments) { executions.incrementAndGet(); return arguments; }
        };
        List<ToolCallback> tools = List.of(write);
        List<ToolResultPart> receipts = new ArrayList<>();
        ToolResponseMessage response = manager.executeToolCalls(toolOptions(tools, Map.of()), toolCall("write"), List.of(), null, lifecycle(receipts));
        assertThat(response.getResults()).containsExactlyElementsOf(receipts);
        assertThat(executions).hasValue(1);
        assertThat(receipts).singleElement().satisfies(result -> assertThat(result.isError()).isFalse());
    }

    @Test
    void successfulCallbackReturnsSuccessStatusToInterceptor() {
        List<ToolCallback> tools = tools((arguments, context) -> "done");
        AtomicReference<ToolCallResponse> observed = new AtomicReference<>();

        List<ToolResultPart> receipts = execute(tools, "write", interceptor((request, handler) -> {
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
        List<ToolCallback> tools = tools((arguments, context) -> {
            if (attempts.incrementAndGet() == 1) throw new IllegalStateException("temporary failure");
            return "saved";
        });
        List<ToolCallResponse> observed = new ArrayList<>();

        List<ToolResultPart> receipts = execute(tools, "write", interceptor((request, handler) -> {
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
        List<ToolCallback> tools = tools((arguments, context) -> "saved");
        AtomicReference<ToolCallResponse> missing = new AtomicReference<>();

        List<ToolResultPart> receipts = execute(tools, "missing", interceptor((request, handler) -> {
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
        List<ToolCallback> tools = tools((arguments, context) -> { throw failure; });
        List<ToolResultPart> receipts = new ArrayList<>();
        ToolCallLifecycle lifecycle = new ToolCallLifecycle(List.of(new ToolCallLifecycleListener() {
            public void afterToolCall(ToolContext context, ToolCallOutcome result) {
                outcome.set(result);
            }
        }), exception -> {
            assertThat(exception).isSameAs(failure);
            return "processed invalid input";
        }, (receipt, duration) -> receipts.add(receipt));
        AtomicReference<ToolCallResponse> observed = new AtomicReference<>();

        manager.executeToolCalls(toolOptions(tools, Map.of()), toolCall("write"), List.of(interceptor((request, handler) -> {
            ToolCallResponse response = handler.call(request);
            observed.set(response);
            return response;
        })), null, lifecycle);

        assertThat(observed.get().getResult()).isEqualTo("processed invalid input");
        assertThat(observed.get().getStatus()).isNull();
        assertThat(observed.get().isError()).isFalse();
        assertThat(outcome.get().getFailure()).isSameAs(failure);
    }

    @Test
    void defaultToolExceptionProcessorExposesTheCauseMessageToInterceptor() {
        ToolExecutionException failure = new ToolExecutionException(definition(), new IllegalArgumentException("invalid input"));
        List<ToolCallback> tools = tools((arguments, context) -> { throw failure; });
        AtomicReference<ToolCallResponse> observed = new AtomicReference<>();

        execute(tools, "write", interceptor((request, handler) -> {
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
        OverAllState state = new OverAllState(new CheckpointState(new SystemState(List.of(), null), Map.of("businessValue", "state value")));
        ToolCallExecutionContext executionContext = new ToolCallExecutionContext(config, state);
        AtomicReference<Map<String, Object>> callbackContext = new AtomicReference<>();
        List<ToolCallback> tools = tools((arguments, context) -> {
            callbackContext.set(context.getContext());
            return "done";
        });
        List<ToolResultPart> receipts = new ArrayList<>();
        ToolCallingChatOptions options = toolOptions(tools, Map.of("businessValue", "state value", "shared", "option"));

        manager.executeToolCalls(options, toolCall("write"), List.of(interceptor((request, handler) -> {
            assertThat(request.getContext()).isEqualTo(config.metadata());
            assertThat(request.getExecutionContext()).containsSame(executionContext);
            assertThat(executionContext.config()).isSameAs(config);
            assertThat(executionContext.state()).isSameAs(state);
            assertThat(executionContext.threadId()).contains("session");
            assertThat(executionContext.checkpointId()).isEmpty();
            ToolCallRequest copy = ToolCallRequest.builder(request).arguments("{\"changed\":true}").build();
            assertThat(copy.getExecutionContext()).containsSame(executionContext);
            copy.getContext().put("shared", "interceptor");
            return handler.call(copy);
        })), executionContext, lifecycle(receipts));

        assertThat(callbackContext.get()).containsEntry("businessValue", "state value")
                .containsEntry("shared", "interceptor").containsEntry("runId", "run");
        assertThat(callbackContext.get().keySet()).noneMatch(key -> key.endsWith(".eventSink") || key.endsWith(".receiptWriter"));
        assertThat(new ToolCallExecutionContext(new RunnableConfig(null, Map.of("checkpointId", "checkpoint")), state)
                .checkpointId()).contains("checkpoint");
        assertThat(config.metadata("shared")).contains("metadata");
    }

    @Test
    void executionWithoutTypedStateDoesNotInventItOrExposeLifecycle() {
        List<ToolCallback> tools = tools((arguments, context) -> "done");
        execute(tools, "write", interceptor((request, handler) -> {
            assertThat(request.getExecutionContext()).isEmpty();
            assertThat(request.getContext()).isEmpty();
            return handler.call(request);
        }));
    }

    @Test
    void receiptFailureStopsTheBatchAndNotifiesFailureAndSkippedWithoutCompletion() {
        AtomicInteger calls = new AtomicInteger();
        List<ToolCallOutcome.Status> outcomes = new ArrayList<>();
        List<AgentEvent> events = new ArrayList<>();
        RuntimeException failure = new IllegalStateException("database unavailable");
        ToolCallLifecycle lifecycle = new ToolCallLifecycle(List.of(new ToolCallLifecycleListener() {
            public void afterToolCall(ToolContext context, ToolCallOutcome result) {
                outcomes.add(result.getStatus());
            }
        }, AgentRunHelper.sseToolListener(events::add)), exception -> "error", (receipt, duration) -> { throw failure; });
        AssistantMessage batch = AssistantMessage.builder().toolCalls(List.of(
                new AssistantMessage.ToolCall("first", "function", "write", "{}"),
                new AssistantMessage.ToolCall("second", "function", "write", "{}"))).build();

        assertThatThrownBy(() -> manager.executeToolCalls(toolOptions(tools((arguments, context) -> {
            calls.incrementAndGet(); return "done";
        }), Map.of()), batch, List.of(), null, lifecycle)).isSameAs(failure);

        assertThat(calls).hasValue(1);
        assertThat(outcomes).containsExactly(ToolCallOutcome.Status.RECEIPT_WRITE_FAILED, ToolCallOutcome.Status.SKIPPED_BEFORE_EXECUTION);
        assertThat(events).extracting(AgentEvent::getType).containsExactly(AgentEventTypeEnum.TOOL_STARTED);
    }

    @Test
    void listenerFailuresDoNotPreventReceiptsOrLaterListeners() {
        List<ToolResultPart> receipts = new ArrayList<>();
        List<AgentEvent> events = new ArrayList<>();
        ToolCallLifecycleListener broken = new ToolCallLifecycleListener() {
            public void beforeToolCall(ToolCallRequestContext request, ToolContext context) { throw new IllegalStateException("before"); }
            public void afterToolCall(ToolContext context, ToolCallOutcome outcome) { throw new IllegalStateException("after"); }
        };
        ToolCallLifecycle lifecycle = new ToolCallLifecycle(List.of(broken, AgentRunHelper.sseToolListener(events::add)),
                exception -> "error", (receipt, duration) -> receipts.add(receipt));
        manager.executeToolCalls(toolOptions(tools((arguments, context) -> "done"), Map.of()), toolCall("write"), List.of(), null, lifecycle);
        assertThat(receipts).singleElement().satisfies(receipt -> assertThat(receipt.toToolResponse().responseData()).isEqualTo("done"));
        assertThat(events).extracting(AgentEvent::getType).containsExactly(AgentEventTypeEnum.TOOL_STARTED, AgentEventTypeEnum.TOOL_COMPLETED);
    }

    private static List<ToolCallback> tools(BiFunction<String, ToolContext, String> callback) {
        return List.of(tool(callback));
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

    private List<ToolResultPart> execute(List<ToolCallback> tools, String toolName, ToolInterceptor interceptor) {
        List<ToolResultPart> receipts = new ArrayList<>();
        manager.executeToolCalls(toolOptions(tools, Map.of()), toolCall(toolName), List.of(interceptor), null, lifecycle(receipts));
        return receipts;
    }

    private static ToolCallLifecycle lifecycle(List<ToolResultPart> receipts) {
        return new ToolCallLifecycle(List.of(), DefaultToolExecutionExceptionProcessor.builder().alwaysThrow(false).build(),
                (receipt, duration) -> receipts.add(receipt));
    }

    private static ToolCallingChatOptions toolOptions(List<ToolCallback> tools, Map<String, Object> context) {
        return ToolCallingChatOptions.builder().toolCallbacks(tools)
                .toolContext(context).toolContext("agentName", "agent").toolContext(ToolCallRequestContext.SESSION_ID, "session")
                .toolContext(ToolCallRequestContext.RUN_ID, "run").toolContext(ToolCallRequestContext.MODEL_ITERATION, 1)
                .toolContext(ToolCallRequestContext.ASSISTANT_MESSAGE_SEQUENCE, 1).build();
    }

    private static AssistantMessage toolCall(String toolName) {
        return AssistantMessage.builder().toolCalls(List.of(
                new AssistantMessage.ToolCall("call", "function", toolName, "{}"))).build();
    }
}
