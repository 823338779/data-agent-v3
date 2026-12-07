package com.dataagent.app.agent;

import com.dataagent.runtime.agent.interceptor.InterceptorChain;
import com.dataagent.runtime.agent.ModelRequest;
import com.dataagent.runtime.agent.interceptor.StreamingModelInterceptor;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import reactor.core.publisher.Flux;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StreamingInterceptorChainTest {
    @Test
    void lifecycleIsLazyAndEveryCallbackReceivesTheFullyThreadedRequest() {
        List<String> events = new ArrayList<>();
        List<ModelRequest> callbackRequests = new ArrayList<>();
        ModelRequest original = ModelRequest.builder().context(Map.of("original", true)).build();
        StreamingModelInterceptor first = new StreamingModelInterceptor() {
            @Override
            public ModelRequest beforeStreamCall(ModelRequest request) {
                events.add("first-before");
                return ModelRequest.builder(request).context(Map.of("first", true)).build();
            }

            @Override
            public ChatResponse onStreamChunk(ChatResponse chunk, ModelRequest request) {
                events.add("first-chunk");
                callbackRequests.add(request);
                return chunk;
            }

            @Override
            public void afterStreamComplete(AssistantMessage message, ModelRequest request) {
                events.add("first-complete");
                callbackRequests.add(request);
            }
        };
        StreamingModelInterceptor second = new StreamingModelInterceptor() {
            @Override
            public ModelRequest beforeStreamCall(ModelRequest request) {
                events.add("second-before");
                assertThat(request.getContext()).containsEntry("first", true);
                return ModelRequest.builder(request).context(Map.of("final", true)).build();
            }

            @Override
            public ChatResponse onStreamChunk(ChatResponse chunk, ModelRequest request) {
                events.add("second-chunk");
                callbackRequests.add(request);
                return chunk;
            }

            @Override
            public void afterStreamComplete(AssistantMessage message, ModelRequest request) {
                events.add("second-complete");
                callbackRequests.add(request);
            }
        };
        Flux<ChatResponse> stream = InterceptorChain.applyStreamingInterceptors(List.of(first, second),
                Flux.defer(() -> {
                    events.add("model");
                    assertThat(original.getContext()).containsExactlyEntriesOf(Map.of("original", true));
                    return Flux.just(chunk("answer"));
                }), original);

        assertThat(events).isEmpty();
        assertThat(stream.map(response -> response.getResult().getOutput().getText()).collectList().block())
                .containsExactly("answer");
        assertThat(events).containsExactly("first-before", "second-before", "model", "first-chunk",
                "second-chunk", "first-complete", "second-complete");
        assertThat(callbackRequests).hasSize(4).allSatisfy(request -> {
            assertThat(request).isSameAs(callbackRequests.get(0));
            assertThat(request.getContext()).containsExactlyEntriesOf(Map.of("final", true));
        });
    }

    @Test
    void chunksAreTransformedAndDroppedInRegistrationOrderAndEachStageAggregatesItsOutput() {
        List<String> secondInput = new ArrayList<>();
        List<String> completions = new ArrayList<>();
        StreamingModelInterceptor first = new StreamingModelInterceptor() {
            @Override
            public ChatResponse onStreamChunk(ChatResponse response, ModelRequest request) {
                String text = response.getResult().getOutput().getText();
                return "drop".equals(text) ? null : chunk(text.toUpperCase(java.util.Locale.ROOT));
            }

            @Override
            public void afterStreamComplete(AssistantMessage message, ModelRequest request) {
                completions.add("first:" + message.getText());
            }
        };
        StreamingModelInterceptor second = new StreamingModelInterceptor() {
            @Override
            public ChatResponse onStreamChunk(ChatResponse response, ModelRequest request) {
                String text = response.getResult().getOutput().getText();
                secondInput.add(text);
                return "B".equals(text) ? null : chunk(text + "!");
            }

            @Override
            public void afterStreamComplete(AssistantMessage message, ModelRequest request) {
                completions.add("second:" + message.getText());
            }
        };

        List<String> output = InterceptorChain.applyStreamingInterceptors(List.of(first, second),
                Flux.just(chunk("a"), chunk("drop"), chunk("b")), ModelRequest.builder().build())
                .map(response -> response.getResult().getOutput().getText()).collectList().block();

        assertThat(output).containsExactly("A!");
        assertThat(secondInput).containsExactly("A", "B");
        assertThat(completions).containsExactly("first:AB", "second:A!");
    }

    @Test
    void emptyAndFullyDroppedStreamsCompleteWithAnEmptyMessage() {
        List<String> completions = new ArrayList<>();
        StreamingModelInterceptor drop = new StreamingModelInterceptor() {
            @Override
            public ChatResponse onStreamChunk(ChatResponse response, ModelRequest request) {
                return null;
            }

            @Override
            public void afterStreamComplete(AssistantMessage message, ModelRequest request) {
                completions.add(message.getText());
            }
        };

        assertThat(InterceptorChain.applyStreamingInterceptors(List.of(drop), Flux.empty(),
                ModelRequest.builder().build()).collectList().block()).isEmpty();
        assertThat(InterceptorChain.applyStreamingInterceptors(List.of(drop), Flux.just(chunk("hidden")),
                ModelRequest.builder().build()).collectList().block()).isEmpty();
        assertThat(completions).containsExactly("", "");
    }

    @Test
    void streamErrorsNotifyEachInterceptorWithoutCompletingAPartialMessage() {
        List<Throwable> errors = new ArrayList<>();
        List<String> completions = new ArrayList<>();
        List<ModelRequest> errorRequests = new ArrayList<>();
        IllegalStateException failure = new IllegalStateException("stream failed");
        StreamingModelInterceptor observer = new StreamingModelInterceptor() {
            @Override
            public ModelRequest beforeStreamCall(ModelRequest request) {
                return ModelRequest.builder(request).context(Map.of("final", true)).build();
            }

            @Override
            public void afterStreamComplete(AssistantMessage message, ModelRequest request) {
                completions.add(message.getText());
            }

            @Override
            public void onStreamError(Throwable error, ModelRequest request) {
                errors.add(error);
                errorRequests.add(request);
            }
        };
        Flux<ChatResponse> source = Flux.concat(Flux.just(chunk("partial")), Flux.error(failure));

        assertThatThrownBy(() -> InterceptorChain.applyStreamingInterceptors(List.of(observer, observer),
                source, ModelRequest.builder().build()).blockLast()).isSameAs(failure);
        assertThat(errors).containsExactly(failure, failure);
        assertThat(completions).isEmpty();
        assertThat(errorRequests).hasSize(2).allSatisfy(request -> {
            assertThat(request).isSameAs(errorRequests.get(0));
            assertThat(request.getContext()).containsExactlyEntriesOf(Map.of("final", true));
        });
    }

    @Test
    void startupFailureNotifiesAllInterceptorsAndPreservesOriginalErrorWhenACallbackFails() {
        IllegalStateException failure = new IllegalStateException("startup failed");
        IllegalArgumentException callbackFailure = new IllegalArgumentException("callback failed");
        List<ModelRequest> errorRequests = new ArrayList<>();
        AtomicInteger subscriptions = new AtomicInteger();
        StreamingModelInterceptor first = new StreamingModelInterceptor() {
            @Override
            public ModelRequest beforeStreamCall(ModelRequest request) {
                return ModelRequest.builder(request).context(Map.of("threaded", true)).build();
            }

            @Override
            public void onStreamError(Throwable error, ModelRequest request) {
                errorRequests.add(request);
                assertThat(error).isSameAs(failure);
                throw callbackFailure;
            }
        };
        StreamingModelInterceptor second = new StreamingModelInterceptor() {
            @Override
            public ModelRequest beforeStreamCall(ModelRequest request) {
                throw failure;
            }

            @Override
            public void onStreamError(Throwable error, ModelRequest request) {
                errorRequests.add(request);
                assertThat(error).isSameAs(failure);
            }
        };
        Flux<ChatResponse> source = Flux.defer(() -> {
            subscriptions.incrementAndGet();
            return Flux.just(chunk("unused"));
        });

        ModelRequest original = ModelRequest.builder().context(Map.of("original", true)).build();
        assertThatThrownBy(() -> InterceptorChain.applyStreamingInterceptors(List.of(first, second), source,
                original).blockLast()).isSameAs(failure);
        assertThat(subscriptions).hasValue(0);
        assertThat(failure.getSuppressed()).contains(callbackFailure);
        assertThat(errorRequests).hasSize(2).allSatisfy(request -> {
            assertThat(request).isNotSameAs(original).isSameAs(errorRequests.get(0));
            assertThat(request.getContext()).containsExactlyEntriesOf(Map.of("original", true));
        });
    }

    @Test
    void retryAndRepeatedSubscriptionsUseFreshRequestsAndAggregationBuffers() {
        ModelRequest original = ModelRequest.builder().messages(List.of(new UserMessage("question")))
                .options(ToolCallingChatOptions.builder().temperature(0.25).build()).build();
        AtomicInteger subscriptions = new AtomicInteger();
        List<ModelRequest> requests = new ArrayList<>();
        List<Throwable> errors = new ArrayList<>();
        List<String> completions = new ArrayList<>();
        StreamingModelInterceptor interceptor = new StreamingModelInterceptor() {
            @Override
            public ModelRequest beforeStreamCall(ModelRequest request) {
                assertThat(request.getContext()).isEmpty();
                assertThat(request.getMessages()).hasSize(1);
                assertThat(request.getOptions()).isNotSameAs(original.getOptions());
                assertThat(request.getOptions().getTemperature()).isEqualTo(0.25);
                requests.add(request);
                request.getContext().put("subscription", requests.size());
                request.getMessages().add(new UserMessage("local"));
                return request;
            }

            @Override
            public void afterStreamComplete(AssistantMessage message, ModelRequest request) {
                completions.add(message.getText());
            }

            @Override
            public void onStreamError(Throwable error, ModelRequest request) {
                errors.add(error);
            }
        };
        Flux<ChatResponse> source = Flux.defer(() -> subscriptions.incrementAndGet() == 1
                ? Flux.concat(Flux.just(chunk("failed")), Flux.error(new IllegalStateException("retry")))
                : Flux.just(chunk("success")));
        Flux<ChatResponse> stream = InterceptorChain.applyStreamingInterceptors(List.of(interceptor), source, original);

        stream.retry(1).blockLast();
        stream.blockLast();

        assertThat(subscriptions).hasValue(3);
        assertThat(requests).hasSize(3);
        assertThat(requests.get(0)).isNotSameAs(requests.get(1));
        assertThat(requests.get(1).getOptions()).isNotSameAs(requests.get(2).getOptions());
        assertThat(completions).containsExactly("success", "success");
        assertThat(errors).hasSize(1);
        assertThat(original.getMessages()).hasSize(1);
        assertThat(original.getContext()).isEmpty();
    }

    @Test
    void cancellationDoesNotReportCompletionOrError() {
        List<Throwable> errors = new ArrayList<>();
        List<String> completions = new ArrayList<>();
        Flux<ChatResponse> source = Flux.concat(Flux.just(chunk("partial")), Flux.never());

        assertThat(InterceptorChain.applyStreamingInterceptors(List.of(observer(errors, completions)), source,
                ModelRequest.builder().build()).take(1).collectList().block()).hasSize(1);
        assertThat(completions).isEmpty();
        assertThat(errors).isEmpty();
    }

    private static StreamingModelInterceptor observer(List<Throwable> errors, List<String> completions) {
        return new StreamingModelInterceptor() {
            @Override
            public void afterStreamComplete(AssistantMessage message, ModelRequest request) {
                completions.add(message.getText());
            }

            @Override
            public void onStreamError(Throwable error, ModelRequest request) {
                errors.add(error);
            }
        };
    }

    private static ChatResponse chunk(String text) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
    }
}
