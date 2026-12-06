package com.metricplatform.runtimeimpl.config;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import com.metricplatform.runtimeimpl.tool.executor.AgentToolCallingManager;
import com.metricplatform.runtimeimpl.tool.git.GiteaClient;
import com.metricplatform.runtimeimpl.agent.Hook;
import com.metricplatform.runtimeimpl.agent.Interceptor;
import com.metricplatform.runtimeimpl.agent.StreamingModelInterceptor;
import com.metricplatform.runtimeimpl.agent.SummarizationHook;
import com.metricplatform.runtimeimpl.agent.ToolCallLifecycleListener;
import com.metricplatform.runtimeimpl.api.ChatService;
import com.metricplatform.runtimeimpl.analysis.SalesAnalysisWorkflow;
import com.metricplatform.runtimeimpl.analysis.SalesEvidenceSource;
import com.metricplatform.runtimeimpl.account.AccountService;
import com.metricplatform.runtimeimpl.persistence.PostgresSaver;
import com.metricplatform.runtimeimpl.persistence.service.GitChangeSetStore;

import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.responses.OpenAiResponsesChatModel;
import org.springframework.ai.openai.responses.OpenAiResponsesChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.Assert;

/**
 * 模型未配置时仍启动 API，由配置端点解释缺失项。
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ChatProperties.class)
public class ChatConfiguration {

    /** 只为本应用的 Agent 组装带持久化生命周期的工具管理器。 */
    @Bean
    AgentToolCallingManager agentToolCallingManager(List<ToolCallback> tools, List<ToolCallLifecycleListener> listeners) {
        ArrayList<ToolCallback> callbacks = new ArrayList<>(tools);
        callbacks.sort(Comparator.comparing(tool -> tool.getToolDefinition().name()));
        return new AgentToolCallingManager.Builder().toolCallbacks(callbacks).toolCallListeners(listeners).build();
    }

    @Bean
    @DependsOnDatabaseInitialization
    ChatService chatService(ChatProperties properties, ObjectProvider<ChatModel> models, PostgresSaver saver,
            AgentToolCallingManager tools, GiteaClient gitea, GitChangeSetStore changes, AccountService accounts, List<Hook> hooks,
            List<Interceptor> interceptors, List<StreamingModelInterceptor> streamingInterceptors,
            ObjectProvider<SalesEvidenceSource> salesEvidence,
            @Value("${app.chat.max-tokens-before-summary}") int maxTokensBeforeSummary,
            @Value("${app.chat.messages-to-keep}") int messagesToKeep) {
        ChatModel model = models.getIfAvailable();
        ChatProperties.ModelEndpoint chat = properties.chatEndpoint();
        if (model == null && chat.configured()) {
            model = createModel(properties.getProvider(), chat, null);
        }
        ArrayList<Hook> configuredHooks = new ArrayList<>(hooks);
        if (model != null) {
            SummaryModelProperties summary = properties.getSummary();
            ChatProperties.ModelEndpoint endpoint = properties.summaryEndpoint();
            ChatModel summaryModel = model;
            if (summary.explicitlyConfigured() || endpoint.configured()) {
                summaryModel = createModel(summary.providerName(), endpoint, summary.getMaxTokens());
            }
            configuredHooks.add(0, new SummarizationHook(summaryModel, maxTokensBeforeSummary, messagesToKeep));
        }
        // 迁移后、对话服务对外可用前，收尾上一个单实例留下的活动运行。
        saver.interruptActive();
        var analysis = new SalesAnalysisWorkflow(salesEvidence.getIfAvailable());
        return new ChatService(properties, model, saver, tools, configuredHooks, interceptors, streamingInterceptors,
                gitea, changes, accounts, analysis);
    }

    private static ChatModel createModel(String provider, ChatProperties.ModelEndpoint endpoint, Integer maxTokens) {
        Assert.hasText(endpoint.apiKey(), provider + " 缺少 api-key");
        Assert.hasText(endpoint.model(), provider + " 缺少模型名");
        Assert.hasText(endpoint.baseUrl(), provider + " 缺少 base-url");
        Assert.notNull(endpoint.protocol(), provider + " 缺少 protocol");
        return switch (endpoint.protocol()) {
            case RESPONSES -> OpenAiResponsesChatModel.builder().options(OpenAiResponsesChatOptions.builder()
                    .baseUrl(endpoint.baseUrl()).apiKey(endpoint.apiKey()).model(endpoint.model())
                    .maxOutputTokens(maxTokens).timeout(Duration.ofSeconds(60)).maxRetries(0).build()).build();
            case CHAT_COMPLETIONS -> OpenAiChatModel.builder().options(OpenAiChatOptions.builder()
                    .baseUrl(endpoint.baseUrl()).apiKey(endpoint.apiKey()).model(endpoint.model())
                    .maxTokens(maxTokens).timeout(Duration.ofSeconds(60)).maxRetries(0).build()).build();
        };
    }
}
