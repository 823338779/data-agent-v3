package com.metricplatform.runtimeimpl.api;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import com.metricplatform.runtimeimpl.agent.AgentEvent;
import com.metricplatform.runtimeimpl.agent.ReactAgent;
import com.metricplatform.runtimeimpl.config.ChatProperties;
import com.metricplatform.runtimeimpl.persistence.ConversationStore;
import com.metricplatform.runtimeimpl.persistence.Saver;

import org.springframework.ai.chat.model.ChatModel;
import org.springframework.http.HttpStatus;
import org.springframework.util.StringUtils;
import org.springframework.web.server.ResponseStatusException;

import reactor.core.publisher.Flux;

/**
 * 复用单个 Agent 实例，保证 HTTP 请求之间可以延续同一会话。
 */
public class ChatService {

    private final ChatProperties properties;

    private final ReactAgent agent;

    private final Saver saver;

    public ChatService(ChatProperties properties, ChatModel model, Saver saver) {
        this.properties = properties;
        this.saver = saver;
        this.agent = model == null ? null : ReactAgent.builder().name("runtime-assistant")
                .model(model).saver(saver).tools(new ChatTools()).maxIterations(properties.maxIterations())
                .systemPrompt("你是一个中文对话助手。需要计算或查询时间时使用提供的工具，根据实际工具结果回答。"
                        + "请简洁清晰地回答，不编造未查询的信息，也不输出隐藏推理过程。")
                .build();
    }

    public Configuration configuration() {
        List<String> missing = new ArrayList<>();
        if (this.agent == null) {
            if (!StringUtils.hasText(this.properties.apiKey())) {
                missing.add("AI_API_KEY");
            }
            if (!StringUtils.hasText(this.properties.model())) {
                missing.add("AI_MODEL");
            }
        }
        return new Configuration(this.agent != null,
                StringUtils.hasText(this.properties.model()) ? this.properties.model() : null,
                this.properties.baseUrl(), this.properties.maxIterations(), List.copyOf(missing),
                List.of(new ToolInfo("calculate", "四则运算"), new ToolInfo("currentTime", "查询当前时间")));
    }

    public Flux<AgentEvent> stream(ChatRequest request) {
        return requireAgent().stream(request.message(), request.threadId());
    }

    public List<ConversationStore.Summary> recent() {
        return this.saver.recent();
    }

    public Optional<ConversationView> history(String threadId) {
        return this.saver.snapshot(threadId).map(ConversationView::from);
    }

    public void clearMemory(String threadId) {
        this.saver.clear(threadId);
    }

    private ReactAgent requireAgent() {
        if (this.agent == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "尚未配置模型，请在服务端设置 AI_API_KEY 和 AI_MODEL 后重启。");
        }
        return this.agent;
    }

    public record Configuration(boolean configured, String model, String baseUrl, int maxIterations,
            List<String> missing, List<ToolInfo> tools) {
    }

    public record ToolInfo(String name, String description) {
    }
}
