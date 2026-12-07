package com.dataagent.runtime.agent.interceptor;

import com.dataagent.runtime.agent.ModelInterceptor;
import com.dataagent.runtime.agent.ModelRequest;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;

/**
 * 拦截模型流式分块；每次订阅独立执行生命周期，按注册顺序处理分块。
 * 前置回调只传递后续回调所需的请求上下文；修改实际模型请求应使用 {@link ModelInterceptor}。
 */
public interface StreamingModelInterceptor {
    /**
     * 订阅源流前调用，返回的请求继续传入后续前置回调。
     * 所有前置回调完成后，各分块、完成和流错误回调接收最终请求。
     */
    default ModelRequest beforeStreamCall(ModelRequest request) {
        return request;
    }

    /** 改写或观察分块；返回 null 丢弃该分块，后续拦截器和本层聚合均不再接收它。 */
    default ChatResponse onStreamChunk(ChatResponse chunk, ModelRequest request) {
        return chunk;
    }

    /** 正常完成时接收本层发出分块的聚合消息；空流产生空消息，异常和取消不会触发。 */
    default void afterStreamComplete(AssistantMessage aggregatedMessage, ModelRequest request) {
    }

    /** 流异常时接收最终请求；前置回调失败时，所有拦截器接收本次订阅的初始请求副本。 */
    default void onStreamError(Throwable error, ModelRequest request) {
    }
}
