package com.dataagent.app.config;

import com.dataagent.model.config.ModelEndpoint;
import com.dataagent.model.config.ChatProperties;
import com.dataagent.model.config.SummaryModelProperties;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import com.dataagent.runtime.agent.ReactAgent;

import com.dataagent.tool.chat.AskUserTool;
import com.dataagent.tool.git.GiteaClient;
import com.dataagent.tool.knowledge.SearchKnowledgeTool;
import com.dataagent.tool.metric.QueryMetricsTool;
import com.dataagent.tool.metric.QuerySqlTool;
import com.dataagent.tool.workflow.StartWorkflowTool;
import com.dataagent.runtime.hook.Hook;
import com.dataagent.runtime.interceptor.Interceptor;
import com.dataagent.runtime.hook.SummarizationHook;
import com.dataagent.model.tool.ToolCallLifecycleListener;
import com.dataagent.app.api.ChatService;
import com.dataagent.runtime.workflow.AbstractWorkflowDefinition;
import com.dataagent.runtime.workflow.WorkflowGraph;
import com.dataagent.runtime.workflow.WorkflowStarter;
import com.dataagent.app.account.AccountService;
import com.dataagent.app.PostgresConversationStore;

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
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.Assert;

/**
 * 模型未配置时仍启动 API，由配置端点解释缺失项。
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ChatProperties.class)
public class ChatConfiguration {

    @Bean
    QueryMetricsTool queryMetricsTool(@Value("${app.metric-platform.url:http://127.0.0.1:8090}") String platformUrl,
            AccountService accountService) throws IOException {
        return new QueryMetricsTool(platformUrl, accountService::platformToken);
    }

    @Bean
    QuerySqlTool querySqlTool(@Value("${app.metric-platform.url:http://127.0.0.1:8090}") String platformUrl,
            AccountService accountService, GiteaClient giteaClient) throws IOException {
        return new QuerySqlTool(platformUrl, accountService::platformToken, giteaClient);
    }

    @Bean
    Supplier<ReactAgent.Builder> reactAgentBuilderFactory(ChatProperties properties, ObjectProvider<ChatModel> models,
            PostgresConversationStore conversationStore, List<ToolCallLifecycleListener> listeners, List<Hook> hooks,
            List<Interceptor> interceptors, ObjectProvider<SearchKnowledgeTool> searchKnowledgeToolProvider,
            @Value("${app.chat.max-tokens-before-summary}") int summaryTriggerTokenCount,
            @Value("${app.chat.messages-to-keep}") int recentMessagesToKeep) {
        ChatModel supplied = models.getIfAvailable();
        ModelEndpoint chatEndpoint = properties.chatEndpoint();
        ChatModel chatModel = supplied == null && chatEndpoint.configured() ? createModel(properties.getProvider(), chatEndpoint, null) : supplied;
        if (chatModel == null) {
            return null;
        }
        ArrayList<Hook> configuredHooks = new ArrayList<>(hooks);
        SummaryModelProperties summary = properties.getSummary();
        ModelEndpoint endpoint = properties.summaryEndpoint();
        ChatModel summaryModel = chatModel;
        if (summary.explicitlyConfigured() || endpoint.configured()) {
            summaryModel = createModel(summary.providerName(), endpoint, summary.getMaxTokens());
        }
        configuredHooks.add(0, new SummarizationHook(summaryModel, summaryTriggerTokenCount, recentMessagesToKeep));
        SearchKnowledgeTool searchKnowledgeTool = searchKnowledgeToolProvider.getIfAvailable();
        List<ToolCallback> defaultTools = searchKnowledgeTool == null ? List.of() : List.of(searchKnowledgeTool);
        return () -> new ReactAgent.Builder().agentName("runtime-assistant")
                .chatModel(chatModel).conversationStore(conversationStore).toolCallListeners(listeners).hooks(configuredHooks)
                .interceptors(interceptors)
                .defaultTools(defaultTools)
                .maxModelIterations(properties.getMaxIterations())
                .systemPrompt("你是本平台的数据助手，帮助用户完成业务开发、数据查询和数据分析。\n"
                        + "本平台基于 dbt 的模型与语义层约定进行二次开发。业务模型和指标定义在 dbt 项目中维护，指标平台按环境发布资产并提供查询服务。\n"
                        + "实际修改仓库里的 dbt 物理模型或 MetricFlow 语义定义，走 dbt-modeling 工作流（startWorkFlow）；只查看、查询、分析或讨论方案时留在普通对话。\n"
                        + "工作流草稿通过审阅确认后由提交节点处理。普通对话中的 git_commit 只用于用户明确要求提交的当前草稿，不能代替工作流审阅。\n"
                        + "用户需要导出 Excel 文档时：先用 query_sql(mode=PREVIEW) 或 query_metrics(mode=QUERY) 小样本核对 SQL 和口径，再调用 export_excel 提交异步导出任务；所有数据计算必须留在 SQL 中完成，formatScript 仅调用内置 agent_excel_sdk 做排版美化，严禁二次计算。");
    }

    @Bean
    WorkflowStarter workflowStarter(PostgresConversationStore conversationStore, List<AbstractWorkflowDefinition> definitions,
            ObjectProvider<Supplier<ReactAgent.Builder>> agentBuilderFactoryProvider) {
        Supplier<ReactAgent.Builder> agentBuilderFactory = agentBuilderFactoryProvider.getIfAvailable();
        List<WorkflowGraph> graphs = agentBuilderFactory == null ? List.of()
                : definitions.stream().map(definition -> definition.build(agentBuilderFactory)).toList();
        return new WorkflowStarter(conversationStore, graphs);
    }

    @Bean
    @DependsOnDatabaseInitialization
    ChatService chatService(ChatProperties properties, PostgresConversationStore conversationStore,
            WorkflowStarter workflowStarter, List<ToolCallback> tools, AccountService accountService,
            ObjectProvider<Supplier<ReactAgent.Builder>> agentBuilderFactoryProvider,
            TransactionTemplate transactionTemplate) {
        // 迁移后、对话服务对外可用前，收尾上一个单实例留下的活动运行。
        conversationStore.interruptActive();
        Supplier<ReactAgent.Builder> agentBuilderFactory = agentBuilderFactoryProvider.getIfAvailable();
        ReactAgent chatAgent = null;
        if (agentBuilderFactory != null) {
            List<ToolCallback> callbacks = new ArrayList<>(tools.stream()
                    .sorted(Comparator.comparing(tool -> tool.getToolDefinition().name())).toList());
            callbacks.add(new AskUserTool());
            Map<String, String> descriptions = workflowStarter.workflowDescriptions();
            if (!descriptions.isEmpty()) {
                callbacks.add(new StartWorkflowTool(descriptions));
            }
            chatAgent = agentBuilderFactory.get().tools(callbacks).workflowStarter(workflowStarter).build();
        }
        return new ChatService(properties, conversationStore, tools, accountService, chatAgent, workflowStarter, transactionTemplate);
    }

    private static ChatModel createModel(String providerName, ModelEndpoint endpoint, Integer maxOutputTokens) {
        Assert.hasText(endpoint.apiKey(), providerName + " 缺少 api-key");
        Assert.hasText(endpoint.model(), providerName + " 缺少模型名");
        Assert.hasText(endpoint.baseUrl(), providerName + " 缺少 base-url");
        Assert.notNull(endpoint.protocol(), providerName + " 缺少 protocol");
        return switch (endpoint.protocol()) {
            case RESPONSES -> OpenAiResponsesChatModel.builder().options(OpenAiResponsesChatOptions.builder()
                    .baseUrl(endpoint.baseUrl()).apiKey(endpoint.apiKey()).model(endpoint.model())
                    .maxOutputTokens(maxOutputTokens).timeout(Duration.ofSeconds(60)).maxRetries(0).build()).build();
            case CHAT_COMPLETIONS -> OpenAiChatModel.builder().options(OpenAiChatOptions.builder()
                    .baseUrl(endpoint.baseUrl()).apiKey(endpoint.apiKey()).model(endpoint.model())
                    .maxTokens(maxOutputTokens).timeout(Duration.ofSeconds(60)).maxRetries(0).build()).build();
        };
    }
}
