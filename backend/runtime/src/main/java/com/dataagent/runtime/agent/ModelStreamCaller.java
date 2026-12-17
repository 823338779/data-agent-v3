package com.dataagent.runtime.agent;

import com.dataagent.model.plan.ExecutionPlan;
import com.dataagent.model.plan.PlanStatus;
import com.dataagent.runtime.plan.PlanPrompt;
import com.dataagent.runtime.plan.PlanState;
import com.dataagent.tool.plan.WriteTodosTool;

import com.dataagent.model.agent.AgentState;
import com.dataagent.model.agent.ModelCallResult;
import com.dataagent.model.tool.AgentTool;
import com.dataagent.runtime.interceptor.ModelInterceptor;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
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
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.responses.OpenAiResponsesChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.util.Assert;
import org.springframework.util.StringUtils;
import reactor.core.publisher.Flux;

/** 保留供应商的推理选项，向模型提供当前 Agent 声明的工具，聚合并校验流式响应。 */
public final class ModelStreamCaller {
    private static final Duration STREAM_TIMEOUT = Duration.ofMinutes(2);

    private final ChatModel chatModel;
    private final List<ModelInterceptor> interceptors;

    public ModelStreamCaller(ChatModel chatModel, List<ModelInterceptor> interceptors) {
        this.interceptors = List.copyOf(interceptors);
        this.chatModel = chatModel;
        ChatOptions defaults = chatModel.getOptions();
        requireDeclaredProviderTools(defaults);
        if (defaults instanceof ToolCallingChatOptions options) {
            Assert.isTrue(options.getToolCallbacks() == null || options.getToolCallbacks().isEmpty(),
                    "工具必须通过 Agent 声明，不能配置在模型默认选项中");
        }
    }

    ToolCallingChatOptions options(RunExecution runExecution, String agentName, Map<String, AgentTool> tools) {
        RunState runState = runExecution.state();
        ToolCallingChatOptions.Builder<?> builder = chatModel.getOptions() instanceof ToolCallingChatOptions defaults
                ? defaults.mutate() : ToolCallingChatOptions.builder();
        return builder.toolCallbacks(List.copyOf(tools.values()))
                .toolContext(runState.toolContext())
                .toolContext(AgentTool.AGENT_NAME, agentName)
                .toolContext(AgentTool.SESSION_ID, runState.sessionId())
                .build();
    }

    private static void requireDeclaredProviderTools(ChatOptions options) {
        Map<String, Object> extra = null;
        if (options instanceof OpenAiResponsesChatOptions responses) {
            Assert.isTrue(responses.getHostedTools() == null || responses.getHostedTools().isEmpty(),
                    "工具必须通过 Agent 声明，不支持 hostedTools");
            extra = responses.getExtraBody();
        } else if (options instanceof OpenAiChatOptions chat) {
            extra = chat.getExtraBody();
        }
        if (extra != null) {
            for (String field : List.of("tools", "functions", "web_search_options", "plugins")) {
                Assert.isTrue(!extra.containsKey(field), "工具必须通过 Agent 声明，不能使用 extraBody." + field);
            }
        }
    }

    ModelCallResult call(RunExecution runExecution, AgentState state, Map<String, AgentTool> tools,
            Map<String, Object> attributes, ToolCallingChatOptions options, String correction) {
        RunState runState = runExecution.state();
        AtomicReference<ToolCallingChatOptions> effective = new AtomicReference<>(options);
        Function<Prompt, Flux<ChatResponse>> chain = prompt -> {
            ToolCallingChatOptions scoped = scopeOptions(prompt.getOptions(), options, tools);
            effective.set(scoped);
            return chatModel.stream(new Prompt(prompt.getInstructions(), scoped));
        };
        for (int i = interceptors.size() - 1; i >= 0; i--) {
            ModelInterceptor interceptor = interceptors.get(i);
            Function<Prompt, Flux<ChatResponse>> next = chain;
            chain = prompt -> interceptor.interceptModel(runState.identity(), state, tools, attributes, prompt, next);
        }
        boolean root = state == runState.chatState();
        ExecutionPlan plan = root ? PlanState.current(state) : null;
        boolean planning = root && (tools.containsKey(WriteTodosTool.NAME) || plan != null);
        boolean publishReasoning = !runState.inWorkflow();
        boolean publishText = !runState.inWorkflow() && (plan == null || plan.status() != PlanStatus.RUNNING);
        Prompt prompt = new Prompt(planning ? PlanPrompt.messages(state, correction) : state.messages(), options);
        ChatResponse response = aggregateStream(chain.apply(prompt), reasoning -> {
            if (publishReasoning) {
                runState.appendPartialReasoning(reasoning);
                runExecution.events().reasoningDelta(runState.modelIteration(), reasoning);
            }
        }, text -> {
            if (publishText) {
                runState.appendPartialText(text);
                runExecution.events().textDelta(runState.modelIteration(), text);
            }
        });
        return new ModelCallResult(requireAssistant(response), effective.get());
    }

    /** 拦截器可以缩小工具范围。工具实现、账号和运行标识始终来自已受理的 Agent。 */
    private ToolCallingChatOptions scopeOptions(ChatOptions requested, ToolCallingChatOptions original,
            Map<String, AgentTool> tools) {
        if (requested == original) return original;
        requireDeclaredProviderTools(requested);
        if (!(requested instanceof ToolCallingChatOptions options)) return original;
        List<ToolCallback> callbacks = options.getToolCallbacks() == null ? List.of() : options.getToolCallbacks();
        List<ToolCallback> selected = callbacks.stream().map(tool -> tool.getToolDefinition().name())
                .distinct().filter(tools::containsKey).<ToolCallback>map(tools::get).toList();
        return options.mutate().toolCallbacks(selected).toolContext(original.getToolContext()).build();
    }

    /** 消费模型流式输出：剥离旧版思考分片、推送思考与可见文本增量并聚合为完整响应。 */
    private ChatResponse aggregateStream(Flux<ChatResponse> source, Consumer<String> onReasoningDelta,
            Consumer<String> onTextDelta) {
        AtomicReference<ChatResponse> aggregatedResponse = new AtomicReference<>();
        Flux<ChatResponse> chunks = source.map(this::separateLegacyReasoning).doOnNext(chunk -> {
            if (chunk.getResult() == null) return;
            for (MessagePart part : chunk.getResult().getOutput().getParts()) {
                if (StreamingParts.partIndex(part) != null && !StreamingParts.isPartial(part)) {
                    continue;
                }
                if (part instanceof ReasoningPart reasoning) {
                    String delta = StringUtils.hasLength(reasoning.text()) ? reasoning.text() : reasoning.summary();
                    if (StringUtils.hasLength(delta)) {
                        onReasoningDelta.accept(delta);
                    }
                } else if (part instanceof TextPart text && !text.text().isEmpty()) {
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

}
