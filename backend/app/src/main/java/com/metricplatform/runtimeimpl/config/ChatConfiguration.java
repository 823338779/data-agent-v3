package com.metricplatform.runtimeimpl.config;

import java.time.Duration;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

import com.metricplatform.runtimeimpl.agent.AgentToolCallingManager;
import com.metricplatform.runtimeimpl.agent.BeforeModelHook;
import com.metricplatform.runtimeimpl.agent.ToolCallLifecycleListener;
import com.metricplatform.runtimeimpl.api.ChatService;
import com.metricplatform.runtimeimpl.api.ChatTools;
import com.metricplatform.runtimeimpl.persistence.PostgresSaver;

import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.openai.responses.OpenAiResponsesChatModel;
import org.springframework.ai.openai.responses.OpenAiResponsesChatOptions;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 模型未配置时仍启动 API，由配置端点解释缺失项。
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ChatProperties.class)
public class ChatConfiguration {

    /** 只为本应用的 Agent 组装带持久化生命周期的工具管理器。 */
    private static AgentToolCallingManager agentToolCallingManager(ObservationRegistry registry, List<ToolCallLifecycleListener> listeners) {
        var callbacks = Arrays.stream(ToolCallbacks.from(new ChatTools()))
                .sorted(Comparator.comparing(tool -> tool.getToolDefinition().name())).toList();
        return AgentToolCallingManager.builder().toolCallbacks(callbacks).toolCallListeners(listeners)
                .observationRegistry(registry).build();
    }

    @Bean
    @DependsOnDatabaseInitialization
    ChatService chatService(ChatProperties properties, ObjectProvider<ChatModel> models, PostgresSaver saver,
            ObservationRegistry registry, List<ToolCallLifecycleListener> listeners,
            ObjectProvider<BeforeModelHook> beforeModelHook) {
        ChatModel model = models.getIfAvailable();
        if (model == null && properties.configured()) {
            // 模型请求统一走 Responses；历史、工具调度及浏览器 SSE 仍由本工程管理。
            model = OpenAiResponsesChatModel.builder().options(OpenAiResponsesChatOptions.builder()
                    .baseUrl(properties.getBaseUrl()).apiKey(properties.getApiKey()).model(properties.getModel())
                    .timeout(Duration.ofSeconds(60)).maxRetries(0).build()).build();
        }
        // 迁移后、对话服务对外可用前，收尾上一个单实例留下的活动运行。
        saver.interruptActive();
        return new ChatService(properties, model, saver, agentToolCallingManager(registry, listeners),
                beforeModelHook.getIfAvailable());
    }
}
