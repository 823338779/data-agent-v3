package dev.reactchat;

import com.alibaba.cloud.ai.graph.NodeOutput;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.agent.hook.skills.SkillsAgentHook;
import com.alibaba.cloud.ai.graph.agent.interceptor.ModelCallHandler;
import com.alibaba.cloud.ai.graph.agent.interceptor.ModelInterceptor;
import com.alibaba.cloud.ai.graph.agent.interceptor.ModelRequest;
import com.alibaba.cloud.ai.graph.agent.interceptor.ModelResponse;
import com.alibaba.cloud.ai.graph.checkpoint.Checkpoint;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;
import com.alibaba.cloud.ai.graph.skills.registry.filesystem.FileSystemSkillRegistry;
import com.alibaba.cloud.ai.graph.streaming.OutputType;
import com.alibaba.cloud.ai.graph.streaming.StreamingOutput;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.function.FunctionToolCallback;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.StringUtils;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;

import java.nio.file.Path;
import java.time.DateTimeException;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

@Configuration
class AgentRuntime {
    private static final String AGENT_NAME = "notebook";
    private static final String PROMPT = "你是对话助手。用用户的语言作答。涉及当前时间时调用时间工具，整理会议时先读取会议纪要技能。";
    private static final String TIME_TOOL = "current_time";
    private static final String TIME_DESCRIPTION = "获取指定 IANA 时区现在的日期和时间。zone 示例：Asia/Tokyo。";
    private static final String MESSAGES = "messages";
    private static final String RESPONSE_CHECK = "require_model_response";
    /** 1.1.2.2 会把上游异常包装成助手消息，只有成功返回的结果携带原始 ChatResponse。 */
    private static final ModelInterceptor REQUIRE_RESPONSE = new ModelInterceptor() {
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
    };

    /** zone 为用户要查询的 IANA 时区名称。 */
    public record TimeQuery(String zone) { }
    /** answer 是用户可见的最终回复，checkpoint 用于下一轮恢复。 */
    record Result(String answer, Checkpoint checkpoint) { }

    @Bean
    ChatModel model(@Value("${chat.model.base-url}") String url, @Value("${chat.model.api-key}") String key,
                    @Value("${chat.model.name}") String name) {
        // 模型服务使用 OpenAI Chat Completions 兼容协议。
        OpenAiApi api = OpenAiApi.builder().baseUrl(url).apiKey(key).build();
        return OpenAiChatModel.builder().openAiApi(api)
                .defaultOptions(OpenAiChatOptions.builder().model(name).build()).build();
    }

    @Bean
    SkillsAgentHook skills(@Value("${CHAT_SKILLS_DIR:./skills}") Path directory) {
        // 只向模型公布技能目录，框架通过 read_skill 按需读取正文。
        FileSystemSkillRegistry registry = FileSystemSkillRegistry.builder()
                .projectSkillsDirectory(directory.toAbsolutePath().toString()).build();
        return SkillsAgentHook.builder().skillRegistry(registry).build();
    }

    @Bean
    ToolCallback timeTool() {
        Function<TimeQuery, String> clock = query -> {
            if (query.zone() == null || query.zone().isBlank()) {
                return "请提供 IANA 时区名称。";
            }
            try {
                return ZonedDateTime.now(ZoneId.of(query.zone())).format(DateTimeFormatter.ISO_ZONED_DATE_TIME);
            } catch (DateTimeException ex) {
                return "无法识别时区，请使用 IANA 时区名称。";
            }
        };
        return FunctionToolCallback.builder(TIME_TOOL, clock).description(TIME_DESCRIPTION)
                .inputType(TimeQuery.class).build();
    }

    static Result run(UUID sessionId, String question, Checkpoint previous, ChatModel model,
                      ToolCallback timeTool, SkillsAgentHook skills, TurnEvents events) throws Exception {
        // 每轮使用独立的工作副本，失败轮次的中间状态不能污染已提交的会话。
        RunnableConfig config = RunnableConfig.builder().threadId(sessionId.toString()).build();
        MemorySaver working = new MemorySaver();
        if (previous != null) {
            working.put(config, previous);
        }
        ReactAgent agent = ReactAgent.builder().name(AGENT_NAME).model(model).systemPrompt(PROMPT)
                .saver(working).releaseThread(false).tools(timeTool).hooks(skills).interceptors(REQUIRE_RESPONSE, events).build();

        // 框架驱动模型与工具循环；最终检查点和可见回复交给同一个数据库事务。
        String answer;
        if (events.streaming()) {
            Flux<NodeOutput> stream = agent.stream(question, config);
            consumeStream(stream, events);
            // 工具调用前的模型文字也可能流出，最终回复以完成检查点中的末条消息为准。
            Object messages = working.get(config).orElseThrow().getState().get(MESSAGES);
            if (!(messages instanceof List<?> history) || history.isEmpty()
                    || !(history.getLast() instanceof AssistantMessage last) || last.hasToolCalls()) {
                throw new IllegalStateException("模型未返回最终消息");
            }
            answer = last.getText();
        } else {
            answer = agent.call(question, config).getText();
        }
        if (answer == null || answer.isBlank()) {
            throw new IllegalStateException("模型未能完成本轮请求");
        }
        return new Result(answer, working.get(config).orElseThrow());
    }

    private static void consumeStream(Flux<NodeOutput> stream, TurnEvents events) throws Exception {
        // 订阅一次，按框架输出类型分发正文增量和工具结果。
        CompletableFuture<Void> finished = new CompletableFuture<>();
        Disposable subscription = stream.subscribe(output -> {
            if (!(output instanceof StreamingOutput<?> part)) {
                return;
            }
            OutputType type = part.getOutputType();
            if (type == OutputType.AGENT_MODEL_STREAMING && part.message() instanceof AssistantMessage message
                    && message.getText() != null && !message.getText().isEmpty()) {
                events.emit(TurnEvents.DELTA, message.getText());
            } else if (type == OutputType.AGENT_TOOL_FINISHED && part.message() instanceof ToolResponseMessage message) {
                events.toolFinished(message);
            }
        }, finished::completeExceptionally, () -> finished.complete(null));

        // SSE 工作线程等待整条流结束，事务才能读取最终检查点并提交。
        try {
            finished.get();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw ex;
        } finally {
            subscription.dispose();
        }
    }
}
