package com.dataagent.runtime.agent;

import com.dataagent.model.agent.AgentRunContext;
import com.dataagent.runtime.helper.ConversationSummarySupport;
import com.dataagent.runtime.interceptor.InterceptorChain;
import com.dataagent.runtime.interceptor.ModelInterceptor;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.part.MessagePart;
import org.springframework.ai.chat.messages.part.ReasoningPart;
import org.springframework.ai.chat.messages.part.StreamingParts;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.metadata.FinishReasonCategory;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.model.MessageAggregator;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.util.StringUtils;
import reactor.core.publisher.Flux;

/** 负责通过模型拦截器链发起流式推理、推送正文增量并聚合校验最终助手响应。 */
final class ModelStreamCaller {
    private static final Duration STREAM_TIMEOUT = Duration.ofMinutes(2);

    private final ChatModel chatModel;
    private final List<ModelInterceptor> modelInterceptors;

    ModelStreamCaller(ChatModel chatModel, List<ModelInterceptor> modelInterceptors) {
        this.chatModel = chatModel;
        this.modelInterceptors = modelInterceptors;
    }

    /** 发起一次模型流式调用，实时回调可见文本增量，返回聚合后的助手消息及生效选项。 */
    CallResult call(Prompt prompt, AgentRunContext callContext,
            UnaryOperator<ToolCallingChatOptions> toolLimiter, Consumer<String> onTextDelta) {
        ModelRequest initialRequest = ModelRequest.fromPrompt(prompt, callContext);
        AtomicReference<ModelRequest> effectiveRequestRef = new AtomicReference<>(initialRequest);
        ModelCallHandler handler = InterceptorChain.chainModelInterceptors(modelInterceptors, intercepted -> {
            ModelRequest effective = ModelRequest.builder(intercepted)
                    .options(toolLimiter.apply(intercepted.getOptions())).build();
            effectiveRequestRef.set(effective);
            return chatModel.stream(ConversationSummarySupport.forInference(effective.toPrompt()));
        });
        ChatResponse response = aggregateStream(handler.call(initialRequest), onTextDelta);
        return new CallResult(requireAssistant(response), effectiveRequestRef.get().getOptions());
    }

    /** 消费模型流式输出：剥离旧版思考分片、推送可见文本增量并聚合为完整响应。 */
    private ChatResponse aggregateStream(Flux<ChatResponse> source, Consumer<String> onTextDelta) {
        AtomicReference<ChatResponse> aggregatedResponse = new AtomicReference<>();
        Flux<ChatResponse> chunks = source.map(this::separateLegacyReasoning).doOnNext(chunk -> {
            if (chunk.getResult() == null) return;
            for (MessagePart part : chunk.getResult().getOutput().getParts()) {
                if (part instanceof TextPart text && !text.text().isEmpty()
                        && (StreamingParts.partIndex(part) == null || StreamingParts.isPartial(part))) {
                    onTextDelta.accept(text.text());
                }
            }
        });
        new MessageAggregator().aggregate(chunks, aggregatedResponse::set).blockLast(STREAM_TIMEOUT);
        return aggregatedResponse.get();
    }

    /** 将使用旧版 metadata.isThought 标记的思考分片转换为标准 ReasoningPart，避免混入公开正文。 */
    private ChatResponse separateLegacyReasoning(ChatResponse response) {
        if (response.getResult() == null) return response;
        Generation generation = response.getResult();
        AssistantMessage output = generation.getOutput();
        if (!Boolean.parseBoolean(String.valueOf(output.getMetadata().get("isThought")))) {
            return response;
        }
        List<MessagePart> parts = new ArrayList<>(output.getParts().size());
        for (MessagePart part : output.getParts()) {
            parts.add(part instanceof TextPart text
                    ? new ReasoningPart(text.text(), null, text.payload(), text.attributes()) : part);
        }
        Map<String, Object> metadata = new LinkedHashMap<>(output.getMetadata());
        metadata.remove("isThought");
        AssistantMessage assistant = AssistantMessage.builder().parts(parts).properties(metadata).build();
        return new ChatResponse(List.of(new Generation(assistant, generation.getMetadata())), response.getMetadata());
    }

    /** 校验聚合后的模型响应包含有效的助手输出，且未因长度截断或安全策略被过滤。 */
    private static AssistantMessage requireAssistant(ChatResponse response) {
        if (response == null || response.getResult() == null || response.getResult().getOutput() == null) {
            throw new IllegalStateException("模型未返回有效消息");
        }
        FinishReasonCategory category = response.getResult().getMetadata().getFinishReasonCategory();
        if (category == FinishReasonCategory.TRUNCATED || category == FinishReasonCategory.FILTERED) {
            throw new IllegalStateException("模型输出被截断或过滤，不能作为完整回答或工具请求：" + category);
        }
        AssistantMessage assistant = response.getResult().getOutput();
        if (!assistant.hasToolCalls() && !StringUtils.hasText(assistant.getText())) {
            throw new IllegalStateException("模型既未返回最终文本，也未请求工具调用");
        }
        return assistant;
    }

    /** 单次模型推理的聚合输出及最终生效的工具选项。 */
    record CallResult(AssistantMessage reply, ToolCallingChatOptions effectiveOptions) {}
}
