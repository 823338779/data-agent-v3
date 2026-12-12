package com.dataagent.runtime.agent;

import com.dataagent.runtime.helper.ConversationSummarySupport;
import java.util.function.UnaryOperator;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import reactor.core.publisher.Flux;

/** 底层模型流式调用处理器：对拦截后的请求施加工具限制并记录最终生效请求。 */
final class StreamingModelCallHandler implements ModelCallHandler {

    private final ChatModel chatModel;
    private final UnaryOperator<ToolCallingChatOptions> toolLimiter;
    private volatile ModelRequest effectiveRequest;

    StreamingModelCallHandler(ChatModel chatModel, UnaryOperator<ToolCallingChatOptions> toolLimiter,
            ModelRequest initialRequest) {
        this.chatModel = chatModel;
        this.toolLimiter = toolLimiter;
        this.effectiveRequest = initialRequest;
    }

    @Override
    public Flux<ChatResponse> call(ModelRequest intercepted) {
        ModelRequest effective = intercepted.toBuilder()
                .options(toolLimiter.apply(intercepted.getOptions())).build();
        this.effectiveRequest = effective;
        return chatModel.stream(ConversationSummarySupport.forInference(effective.toPrompt()));
    }

    ModelRequest effectiveRequest() {
        return effectiveRequest;
    }
}
