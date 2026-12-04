package com.metricplatform.runtimeimpl.api;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import com.metricplatform.runtimeimpl.agent.AgentEvent;
import com.metricplatform.runtimeimpl.agent.AgentToolCallingManager;
import com.metricplatform.runtimeimpl.agent.BeforeModelHook;
import com.metricplatform.runtimeimpl.agent.ReactAgent;
import com.metricplatform.runtimeimpl.config.ChatProperties;
import com.metricplatform.runtimeimpl.persistence.Saver;
import com.metricplatform.runtimeimpl.persistence.ConversationSummary;

import org.springframework.ai.chat.model.ChatModel;
import org.springframework.http.HttpStatus;
import org.springframework.util.StringUtils;
import org.springframework.web.server.ResponseStatusException;

import reactor.core.publisher.Flux;
import tools.jackson.databind.node.ObjectNode;

/**
 * 每次提问创建一个 Agent，跨请求的会话历史由 Saver 保存。
 */
public class ChatService {

    /** 供配置端点生成公开模型配置的服务端设置。 */
    private final ChatProperties properties;

    /** 配置端点和聊天执行共用同一个工具管理器。 */
    private final AgentToolCallingManager agentToolCallingManager;

    /** 每次提问使用相同的模型和工具配置创建独立的 Agent。模型未配置时为空。 */
    private final ReactAgent.Builder agentBuilder;

    /** 在多次提问间共享的持久化会话历史。 */
    private final Saver saver;

    public ChatService(ChatProperties properties, ChatModel model, Saver saver,
            AgentToolCallingManager agentToolCallingManager, BeforeModelHook beforeModelHook) {
        this.agentToolCallingManager = agentToolCallingManager;
        this.properties = properties;
        this.saver = saver;
        this.agentBuilder = model == null ? null : ReactAgent.builder().name("runtime-assistant")
                .model(model).saver(saver).agentToolCallingManager(agentToolCallingManager).beforeModelHook(beforeModelHook)
                .maxIterations(properties.getMaxIterations())
                .systemPrompt("你是一个中文对话助手。需要计算或查询时间时使用提供的工具，根据实际工具结果回答。"
                        + "请简洁清晰地回答，不编造未查询的信息，也不输出隐藏推理过程。");
    }

    public ChatConfigResponse configuration() {
        List<String> missing = new ArrayList<>();
        if (this.agentBuilder == null) {
            if (!StringUtils.hasText(this.properties.getApiKey())) {
                missing.add("AI_API_KEY");
            }
            if (!StringUtils.hasText(this.properties.getModel())) {
                missing.add("AI_MODEL");
            }
        }
        return new ChatConfigResponse(this.agentBuilder != null,
                StringUtils.hasText(this.properties.getModel()) ? this.properties.getModel() : null,
                this.properties.getBaseUrl(), this.properties.getMaxIterations(), List.copyOf(missing),
                agentToolCallingManager.toolDefinitions().stream()
                        .map(tool -> new ChatToolDescriptor(tool.name(), tool.description())).toList());
    }

    public Flux<AgentEvent> stream(ChatRequest request) {
        if (this.agentBuilder == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "尚未配置模型，请在服务端设置 AI_API_KEY 和 AI_MODEL 后重启。");
        }
        return this.agentBuilder.build().stream(request.getMessage(), request.getSessionId());
    }

    public List<ConversationSummary> recent() {
        return this.saver.recent();
    }

    public Optional<ObjectNode> history(String sessionId) {
        return this.saver.snapshot(sessionId).map(ConversationViewMapper::from);
    }

    public void clearMemory(String sessionId) {
        this.saver.clear(sessionId);
    }
}
