package dev.reactchat;

import com.alibaba.cloud.ai.graph.agent.interceptor.ModelCallHandler;
import com.alibaba.cloud.ai.graph.agent.interceptor.ModelInterceptor;
import com.alibaba.cloud.ai.graph.agent.interceptor.ModelRequest;
import com.alibaba.cloud.ai.graph.agent.interceptor.ModelResponse;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.util.StringUtils;
import reactor.core.publisher.Flux;

import java.util.concurrent.atomic.AtomicBoolean;

/** 1.1.2.2 会把上游异常包装成助手消息，只有成功返回的结果携带原始 ChatResponse。 */
final class RequireResponseInterceptor extends ModelInterceptor {
    private static final String RESPONSE_CHECK = "require_model_response";

    @Override
    public String getName() {
        return RESPONSE_CHECK;
    }

    @Override
    public ModelResponse interceptModel(ModelRequest request, ModelCallHandler handler) {
        ModelResponse result = handler.call(request);
        if (result.getMessage() instanceof Flux<?> chunks) {
            // HTTP 正常关闭也可能只送到半条消息；每次模型调用都需收到协议结束原因。
            AtomicBoolean finished = new AtomicBoolean();
            return ModelResponse.of(chunks.cast(ChatResponse.class).doOnNext(chunk -> {
                if (chunk.getResult() != null && StringUtils.hasText(chunk.getResult().getMetadata().getFinishReason())) {
                    finished.set(true);
                }
            }).doOnComplete(() -> {
                if (!finished.get()) {
                    throw new IllegalStateException("模型流在结束标志前中断");
                }
            }));
        }
        if (result.getChatResponse() == null || result.getChatResponse().getResult() == null) {
            throw new IllegalStateException("模型服务未返回结果");
        }
        return result;
    }
}
