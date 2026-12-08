package com.dataagent.app.agent;

import com.dataagent.runtime.interceptor.InterceptorChain;
import com.dataagent.runtime.agent.ModelCallHandler;
import com.dataagent.runtime.interceptor.ModelInterceptor;
import com.dataagent.runtime.agent.ModelRequest;
import com.dataagent.runtime.agent.ModelResponse;
import com.dataagent.runtime.interceptor.ToolCallHandler;
import com.dataagent.runtime.toolexecutor.ToolCallRequest;
import com.dataagent.runtime.toolexecutor.ToolCallResponse;
import com.dataagent.runtime.interceptor.ToolInterceptor;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;

import com.dataagent.runtime.helper.SummarizationHelper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import reactor.core.publisher.Flux;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class InterceptorChainTest {
    @Test
    void firstModelInterceptorWrapsTheOthersAndCanReplaceTheResponse() {
        List<String> events = new ArrayList<>();
        ModelInterceptor first = model((request, handler) -> {
            events.add("first-before");
            ModelResponse response = handler.call(ModelRequest.builder(request)
                    .systemMessage(new SystemMessage("rewritten")).build());
            events.add("first-after");
            return ModelResponse.of(new AssistantMessage(((AssistantMessage) response.getMessage()).getText() + "!"));
        });
        ModelInterceptor second = model((request, handler) -> {
            events.add("second-before");
            ModelResponse response = handler.call(request);
            events.add("second-after");
            return response;
        });
        ModelResponse response = InterceptorChain.chainModelInterceptors(List.of(first, second), request -> {
            events.add("model");
            return ModelResponse.of(new AssistantMessage(request.getSystemMessage().getText()));
        }).call(ModelRequest.builder().build());

        assertThat(events).containsExactly("first-before", "second-before", "model", "second-after", "first-after");
        assertThat(((AssistantMessage) response.getMessage()).getText()).isEqualTo("rewritten!");
    }

    @Test
    void modelInterceptorCanShortCircuitOrRetryAnException() {
        AtomicInteger calls = new AtomicInteger();
        ModelCallHandler base = request -> {
            if (calls.incrementAndGet() == 1) throw new IllegalStateException("temporary");
            return ModelResponse.of(new AssistantMessage("recovered"));
        };
        ModelResponse cached = InterceptorChain.chainModelInterceptors(List.of(model((request, handler) ->
                ModelResponse.of(new AssistantMessage("cached")))), base).call(ModelRequest.builder().build());
        assertThat(((AssistantMessage) cached.getMessage()).getText()).isEqualTo("cached");
        assertThat(calls).hasValue(0);

        ModelResponse retried = InterceptorChain.chainModelInterceptors(List.of(model((request, handler) -> {
            try {
                return handler.call(request);
            } catch (IllegalStateException exception) {
                return handler.call(request);
            }
        })), base).call(ModelRequest.builder().build());
        assertThat(((AssistantMessage) retried.getMessage()).getText()).isEqualTo("recovered");
        assertThat(calls).hasValue(2);
    }

    @Test
    void modelInterceptorCanMapStreamChunksWithoutSubscribingEarly() {
        AtomicInteger subscriptions = new AtomicInteger();
        ModelInterceptor uppercase = model((request, handler) -> {
            Flux<?> chunks = (Flux<?>) handler.call(request).getMessage();
            return ModelResponse.of(chunks.cast(ChatResponse.class).map(chunk -> chatResponse(
                    chunk.getResult().getOutput().getText().toUpperCase(java.util.Locale.ROOT))));
        });
        ModelResponse response = InterceptorChain.chainModelInterceptors(List.of(uppercase), request ->
                ModelResponse.of(Flux.defer(() -> {
                    subscriptions.incrementAndGet();
                    return Flux.just(chatResponse("first"), chatResponse("second"));
                }))).call(ModelRequest.builder().build());

        assertThat(subscriptions).hasValue(0);
        assertThat(((Flux<?>) response.getMessage()).cast(ChatResponse.class)
                .map(chunk -> chunk.getResult().getOutput().getText()).collectList().block())
                .containsExactly("FIRST", "SECOND");
        assertThat(subscriptions).hasValue(1);
    }

    @Test
    void firstToolInterceptorWrapsTheOthersAndCanReplaceArgumentsAndResult() {
        List<String> events = new ArrayList<>();
        ToolInterceptor first = tool((request, handler) -> {
            events.add("first-before");
            ToolCallResponse response = handler.call(ToolCallRequest.builder(request).arguments("changed").build());
            events.add("first-after");
            return ToolCallResponse.success(response.getToolCallId(), response.getToolName(), response.getResult() + "!");
        });
        ToolInterceptor second = tool((request, handler) -> {
            events.add("second-before");
            ToolCallResponse response = handler.call(request);
            events.add("second-after");
            return response;
        });
        ToolCallResponse response = InterceptorChain.chainToolInterceptors(List.of(first, second), request -> {
            events.add("tool");
            return ToolCallResponse.of(request.getToolCallId(), request.getToolName(), request.getArguments());
        }).call(ToolCallRequest.from(new AssistantMessage.ToolCall("id", "function", "lookup", "original")));

        assertThat(events).containsExactly("first-before", "second-before", "tool", "second-after", "first-after");
        assertThat(response.getResult()).isEqualTo("changed!");
        assertThat(response.toToolResultPart().id()).isEqualTo("id");
        assertThat(response.toToolResultPart().name()).isEqualTo("lookup");
        assertThat(response.toToolResultPart().isError()).isFalse();
    }

    @Test
    void toolInterceptorCanShortCircuitAndTurnARetriedExceptionIntoAnErrorResult() {
        AtomicInteger calls = new AtomicInteger();
        ToolCallHandler base = request -> {
            calls.incrementAndGet();
            throw new IllegalStateException("unavailable");
        };
        ToolCallRequest request = ToolCallRequest.builder().toolCallId("id").toolName("lookup").build();
        ToolCallResponse cached = InterceptorChain.chainToolInterceptors(List.of(tool((input, handler) ->
                ToolCallResponse.of(input.getToolCallId(), input.getToolName(), "cached"))), base).call(request);
        assertThat(cached.getResult()).isEqualTo("cached");
        assertThat(calls).hasValue(0);

        ToolCallResponse failed = InterceptorChain.chainToolInterceptors(List.of(tool((input, handler) -> {
            try {
                return handler.call(input);
            } catch (IllegalStateException firstFailure) {
                try {
                    return handler.call(input);
                } catch (IllegalStateException secondFailure) {
                    return ToolCallResponse.error(input.getToolCallId(), input.getToolName(), secondFailure);
                }
            }
        })), base).call(request);
        assertThat(calls).hasValue(2);
        assertThat(failed.isError()).isTrue();
        assertThat(failed.toToolResultPart().isError()).isTrue();
        assertThat(failed.getResult()).isEqualTo("Error: unavailable");
        assertThat(failed.getMetadata()).containsEntry("error", true).containsEntry("errorMessage", "unavailable");
    }

    @Test
    void unhandledExceptionsPropagateThroughBothChains() {
        IllegalStateException failure = new IllegalStateException("failed");
        ModelCallHandler model = InterceptorChain.chainModelInterceptors(List.of(model((request, handler) ->
                handler.call(request))), request -> { throw failure; });
        ToolCallHandler tool = InterceptorChain.chainToolInterceptors(List.of(tool((request, handler) ->
                handler.call(request))), request -> { throw failure; });
        assertThatThrownBy(() -> model.call(ModelRequest.builder().build())).isSameAs(failure);
        assertThatThrownBy(() -> tool.call(ToolCallRequest.builder().build())).isSameAs(failure);
    }

    @Test
    void promptConversionSeparatesSystemInstructionsFromSummaryAndKeepsOriginals() {
        SystemMessage summary = SummarizationHelper.summaryMessage("history");
        SystemMessage system = SystemMessage.builder().text("rules").metadata(Map.of("owner", "app")).build();
        SystemMessage additionalSystem = new SystemMessage("additional");
        UserMessage user = new UserMessage("question");
        List<Message> messages = new ArrayList<>(List.of(summary, system, additionalSystem, user));
        Map<String, Object> context = new HashMap<>(Map.of("sessionId", "session"));
        ToolCallingChatOptions options = ToolCallingChatOptions.builder().model("model")
                .temperature(0.25).toolContext("tenant", "tenant").build();
        Prompt original = new Prompt(messages, options);

        ModelRequest request = ModelRequest.fromPrompt(original, context);
        ModelRequest copy = ModelRequest.builder(request).build();
        copy.getMessages().add(new UserMessage("extra"));
        copy.getContext().put("copy", true);

        assertThat(request.getSystemMessage()).isSameAs(system);
        assertThat(request.getMessages()).containsExactly(summary, additionalSystem, user);
        assertThat(request.getContext()).containsExactlyEntriesOf(Map.of("sessionId", "session"));
        assertThat(context).containsExactlyEntriesOf(Map.of("sessionId", "session"));
        assertThat(request.toPrompt().getInstructions()).containsExactly(system, summary, additionalSystem, user);
        assertThat(request.toPrompt().getInstructions().get(0).getMetadata()).containsEntry("owner", "app");
        assertThat(request.toPrompt().getOptions()).isSameAs(options);
        assertThat(original.getInstructions()).containsExactly(summary, system, additionalSystem, user);
    }

    @Test
    void promptWithOnlySummaryHasNoInstructionSystemMessage() {
        SystemMessage summary = SummarizationHelper.summaryMessage("history");
        UserMessage user = new UserMessage("question");
        ModelRequest request = ModelRequest.fromPrompt(new Prompt(List.of(summary, user)), Map.of());

        assertThat(request.getSystemMessage()).isNull();
        assertThat(request.toPrompt().getInstructions()).containsExactly(summary, user);
    }

    @Test
    void copiedToolRequestContextDoesNotChangeTheOriginal() {
        Map<String, Object> context = new HashMap<>(Map.of("sessionId", "session"));
        ToolCallRequest original = ToolCallRequest.builder()
                .toolCall(new AssistantMessage.ToolCall("id", "function", "lookup", "{}"))
                .context(context).build();
        ToolCallRequest copy = ToolCallRequest.builder(original).arguments("changed").build();
        copy.getContext().put("copy", true);
        original.getContext().put("original", true);

        assertThat(copy.getArguments()).isEqualTo("changed");
        assertThat(original.getArguments()).isEqualTo("{}");
        assertThat(original.getContext()).doesNotContainKey("copy");
        assertThat(context).containsExactlyEntriesOf(Map.of("sessionId", "session"));
    }

    private static ChatResponse chatResponse(String text) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
    }

    private static ModelInterceptor model(BiFunction<ModelRequest, ModelCallHandler, ModelResponse> intercept) {
        return new ModelInterceptor() {
            @Override
            public String getName() { return "model-test"; }
            @Override
            public ModelResponse interceptModel(ModelRequest request, ModelCallHandler handler) {
                return intercept.apply(request, handler);
            }
        };
    }

    private static ToolInterceptor tool(BiFunction<ToolCallRequest, ToolCallHandler, ToolCallResponse> intercept) {
        return new ToolInterceptor() {
            @Override
            public String getName() { return "tool-test"; }
            @Override
            public ToolCallResponse interceptToolCall(ToolCallRequest request, ToolCallHandler handler) {
                return intercept.apply(request, handler);
            }
        };
    }
}

