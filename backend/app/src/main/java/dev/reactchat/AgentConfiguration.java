package dev.reactchat;

import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.store.stores.DatabaseStore;
import com.alibaba.cloud.ai.graph.agent.hook.skills.SkillsAgentHook;
import com.alibaba.cloud.ai.graph.checkpoint.savers.postgresql.CreateOption;
import com.alibaba.cloud.ai.graph.checkpoint.savers.postgresql.PostgresSaver;
import com.alibaba.cloud.ai.graph.skills.registry.filesystem.FileSystemSkillRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.jdbc.autoconfigure.DataSourceProperties;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.nio.file.Path;
import java.util.Optional;

/** 统一装配对话模型、Skill Hook 和检查点保存器。 */
@Configuration(proxyBeanMethods = false)
class AgentConfiguration {
    @Bean
    MessageFilterInterceptor messageFilterInterceptor(@Value("${chat.context.max-messages:20}") int maxMessages) {
        return new MessageFilterInterceptor(maxMessages);
    }

    @Bean
    ChatModel model(@Value("${chat.model.base-url}") String url, @Value("${chat.model.api-key}") String key,
                    @Value("${chat.model.name}") String name, Optional<ContextBudget> budget) {
        // 模型服务使用 OpenAI Chat Completions 兼容协议。
        var options = OpenAiChatOptions.builder().model(name).apiKey(key)
                .baseUrl(url + (url.endsWith("/") ? "v1" : "/v1"));
        budget.ifPresent(context -> options.maxTokens(context.maxOutputTokens()));
        return OpenAiChatModel.builder().options(options.build()).build();
    }

    /** 业务工具记录沿用 Jackson 2，HTTP 转换器由 Spring Boot 配置。 */
    @Bean
    ObjectMapper toolRecordMapper() {
        return new ObjectMapper();
    }

    @ConfigurationProperties("chat.context")
    record ContextBudget(int window, int compressionThreshold, int maxOutputTokens, int summaryMaxTokens) {
        ContextBudget {
            if (compressionThreshold <= 0 || maxOutputTokens <= 0 || compressionThreshold >= window - (long) maxOutputTokens) {
                throw new IllegalArgumentException("上下文窗口必须能容纳历史压缩阈值、输出上限及提示词余量");
            }
            if (summaryMaxTokens <= 0) {
                throw new IllegalArgumentException("摘要输出上限必须为正数");
            }
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(name = "chat.context.window")
    @EnableConfigurationProperties(ContextBudget.class)
    static class ContextConfiguration {
        @Bean
        SummarizationHook summarizationHook(ChatModel model, ContextBudget budget) {
            return new SummarizationHook(model, budget);
        }
    }

    @Bean
    SkillsAgentHook skills(@Value("${CHAT_SKILLS_DIR:./skills}") Path directory) {
        // 只向模型公布技能目录，框架通过 read_skill 按需读取正文。
        FileSystemSkillRegistry registry = FileSystemSkillRegistry.builder()
                .projectSkillsDirectory(directory.toAbsolutePath().toString()).build();
        return SkillsAgentHook.builder().skillRegistry(registry).build();
    }

    @Bean
    @DependsOnDatabaseInitialization
    PostgresSaver postgresCheckpointerSaver(DataSourceProperties properties) {
        // 检查点独立获取连接，避免业务事务占满连接池后等待自身提交；沿用现有 JDBC 配置。
        DataSource dataSource = new DriverManagerDataSource(properties.determineUrl(),
                properties.determineUsername(), properties.determinePassword());
        // 框架负责升级已有检查点表，保留原有检查点和会话数据。
        return PostgresSaver.builder().datasource(dataSource)
                .stateSerializer(StateGraph.DEFAULT_JACKSON_SERIALIZER)
                .maxCachedThreads(0)
                .createOption(CreateOption.CREATE_IF_NOT_EXISTS).build();
    }

    /** 全部会话共享 PostgreSQL 记忆，独立连接保证工具写入不受业务事务回滚影响。 */
    @Bean
    @DependsOnDatabaseInitialization
    DatabaseStore memoryStore(DataSourceProperties properties) {
        return DatabaseStore.fromJdbcUrl(properties.determineUrl(),
                properties.determineUsername(), properties.determinePassword());
    }
}
