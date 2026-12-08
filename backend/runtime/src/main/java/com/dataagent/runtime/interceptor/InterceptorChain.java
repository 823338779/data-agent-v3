package com.dataagent.runtime.interceptor;

import java.util.List;

import com.dataagent.runtime.agent.*;
import com.dataagent.runtime.toolexecutor.ToolCallRequest;
import com.dataagent.runtime.toolexecutor.ToolCallResponse;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.MessageAggregator;
import reactor.core.publisher.Flux;
import reactor.core.publisher.SynchronousSink;

/** 同步调用按注册顺序由外到内包裹；流式分块按注册顺序逐层处理。 */
public final class InterceptorChain {
    private InterceptorChain() {}

    public static ModelCallHandler chainModelInterceptors(List<ModelInterceptor> interceptors,
                                                          ModelCallHandler baseHandler) {
        ModelCallHandler current = baseHandler;
        for (int i = interceptors.size() - 1; i >= 0; i--) {
            ModelInterceptor interceptor = interceptors.get(i);
            ModelCallHandler next = current;
            current = new ModelCallHandler() {
                @Override
                public ModelResponse call(ModelRequest request) {
                    return interceptor.interceptModel(request, next);
                }
            };
        }
        return current;
    }

    public static ToolCallHandler chainToolInterceptors(List<ToolInterceptor> interceptors,
                                                        ToolCallHandler baseHandler) {
        ToolCallHandler current = baseHandler;
        for (int i = interceptors.size() - 1; i >= 0; i--) {
            ToolInterceptor interceptor = interceptors.get(i);
            ToolCallHandler next = current;
            current = new ToolCallHandler() {
                @Override
                public ToolCallResponse call(ToolCallRequest request) {
                    return interceptor.interceptToolCall(request, next);
                }
            };
        }
        return current;
    }

    /**
     * 每次订阅重新执行前置回调并创建各层聚合器，重试不复用请求或聚合状态。
     * 第一个拦截器最先接收模型分块，各层只聚合自己实际发出的分块。
     * 前置回调返回的请求供后续回调使用，不改变已经构建的模型流。
     */
    public static Flux<ChatResponse> applyStreamingInterceptors(List<StreamingModelInterceptor> interceptors,
                                                               Flux<ChatResponse> flux, ModelRequest request) {
        if (interceptors.isEmpty()) {
            return flux;
        }
        return Flux.defer(() -> {
            // ModelRequest 构造器复制消息列表和上下文；模型选项也必须按订阅隔离。
            ModelRequest scopedRequest = ModelRequest.builder(request)
                    .options(request.getOptions() == null ? null : request.getOptions().mutate().build()).build();
            ModelRequest threaded = scopedRequest;
            try {
                for (StreamingModelInterceptor interceptor : interceptors) {
                    threaded = interceptor.beforeStreamCall(threaded);
                }
            } catch (Throwable startupError) {
                // 此时尚未挂接流错误处理器，直接通知所有拦截器并保留原始启动异常。
                for (StreamingModelInterceptor interceptor : interceptors) {
                    try {
                        interceptor.onStreamError(startupError, scopedRequest);
                    } catch (Throwable callbackError) {
                        startupError.addSuppressed(callbackError);
                    }
                }
                return Flux.error(startupError);
            }
            ModelRequest finalRequest = threaded;
            Flux<ChatResponse> current = flux;
            for (StreamingModelInterceptor interceptor : interceptors) {
                Flux<ChatResponse> transformed = current.handle((ChatResponse chunk, SynchronousSink<ChatResponse> sink) -> {
                    ChatResponse result = interceptor.onStreamChunk(chunk, finalRequest);
                    if (result != null) {
                        // 无消息的元数据分块仍向下传递，但不让聚合器读取空输出。
                        if (result.getResult() != null && result.getResult().getOutput() == null) {
                            result = new ChatResponse(List.of(), result.getMetadata());
                        }
                        sink.next(result);
                    }
                });
                current = new MessageAggregator().aggregate(transformed, aggregated ->
                        interceptor.afterStreamComplete(aggregated.getResult().getOutput(), finalRequest))
                        .doOnError(error -> interceptor.onStreamError(error, finalRequest));
            }
            return current;
        });
    }
}
