package com.dataagent.app.agent;

import com.dataagent.model.agent.AgentEvent;
import com.dataagent.model.agent.ToolCallOutcome;
import com.dataagent.runtime.agent.ToolCallHandler;
import com.dataagent.runtime.agent.ToolCallLifecycleListener;
import com.dataagent.runtime.agent.ToolCallRequest;
import com.dataagent.runtime.agent.ToolCallResponse;
import com.dataagent.runtime.agent.ToolInterceptor;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

import com.dataagent.runtime.tool.executor.AgentToolCallingManager;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;
import reactor.core.publisher.FluxSink;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ToolInterceptionCancellationTest {
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void doesNotInvokeAnotherCallbackAfterCancellationInsideInterceptor(boolean cancelBeforeFirstAttempt) {
        AtomicBoolean cancelled = new AtomicBoolean();
        @SuppressWarnings("unchecked")
        FluxSink<AgentEvent> sink = mock(FluxSink.class);
        when(sink.isCancelled()).thenAnswer(invocation -> cancelled.get());
        ToolCallback tool = mock(ToolCallback.class);
        when(tool.getToolDefinition()).thenReturn(ToolDefinition.builder().name("write")
                .description("write").inputSchema("{}").build());
        when(tool.getToolMetadata()).thenReturn(ToolMetadata.builder().build());
        when(tool.call(anyString(), any(ToolContext.class))).thenThrow(new IllegalStateException("first attempt failed"))
                .thenReturn("unexpected second write");
        ToolCallLifecycleListener listener = mock(ToolCallLifecycleListener.class);
        AgentToolCallingManager manager = new AgentToolCallingManager.Builder().toolCallbacks(List.of(tool))
                .toolCallListeners(List.of(listener)).build();
        ToolInterceptor interceptor = new ToolInterceptor() {
            public String getName() { return "cancel_inside_retry"; }
            public ToolCallResponse interceptToolCall(ToolCallRequest request, ToolCallHandler handler) {
                if (!cancelBeforeFirstAttempt) {
                    ToolCallResponse failed = handler.call(request);
                    assertThat(failed.isError()).isTrue();
                    assertThat(failed.getResult()).contains("first attempt failed");
                }
                cancelled.set(true);
                return handler.call(request);
            }
        };
        List<ToolResultPart> receipts = new ArrayList<>();
        Prompt prompt = manager.prepareToolExecution(new Prompt(List.of(new UserMessage("write")),
                manager.modelOptions(null, "agent", "session")), "session", "run", 1, 1, sink,
                (receipt, duration) -> receipts.add(receipt));
        ChatResponse response = new ChatResponse(List.of(new Generation(AssistantMessage.builder().toolCalls(List.of(
                new AssistantMessage.ToolCall("call", "function", "write", "{}"))).build())));

        if (cancelBeforeFirstAttempt) {
            assertThatThrownBy(() -> manager.executeToolCalls(prompt, response, List.of(interceptor)))
                    .isInstanceOf(CancellationException.class);
            assertThat(receipts).isEmpty();
            verify(listener).afterToolCall(any(), any(), argThat(outcome ->
                    outcome.getStatus() == ToolCallOutcome.Status.SKIPPED_BEFORE_EXECUTION));
        } else {
            manager.executeToolCalls(prompt, response, List.of(interceptor));
            assertThat(receipts).hasSize(1);
            assertThat(receipts.get(0).isError()).isTrue();
        }
        verify(tool, times(cancelBeforeFirstAttempt ? 0 : 1)).call(anyString(), any(ToolContext.class));
    }
}
