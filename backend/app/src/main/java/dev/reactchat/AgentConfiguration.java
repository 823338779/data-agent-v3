package dev.reactchat;

import com.alibaba.cloud.ai.graph.agent.hook.skills.SkillsAgentHook;
import com.alibaba.cloud.ai.graph.skills.registry.filesystem.FileSystemSkillRegistry;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.nio.file.Path;
import java.util.Optional;

/** 统一装配对话模型和 Skill Hook。 */
@Configuration(proxyBeanMethods = false)
class AgentConfiguration {
    @Bean
    ChatModel model(@Value("${chat.model.base-url}") String url, @Value("${chat.model.api-key}") String key,
                    @Value("${chat.model.name}") String name, Optional<ContextBudget> budget) {
        // 模型服务使用 OpenAI Chat Completions 兼容协议。
        OpenAiApi api = OpenAiApi.builder().baseUrl(url).apiKey(key).build();
        var options = OpenAiChatOptions.builder().model(name);
        budget.ifPresent(context -> options.maxTokens(context.maxOutputTokens()));
        return OpenAiChatModel.builder().openAiApi(api).defaultOptions(options.build()).build();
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
        HistoryCompressionHook historyCompression(ChatModel model, ContextBudget budget) {
            return new HistoryCompressionHook(model, budget);
        }
    }

    @Bean
    SkillsAgentHook skills(@Value("${CHAT_SKILLS_DIR:./skills}") Path directory) {
        // 只向模型公布技能目录，框架通过 read_skill 按需读取正文。
        FileSystemSkillRegistry registry = FileSystemSkillRegistry.builder()
                .projectSkillsDirectory(directory.toAbsolutePath().toString()).build();
        return SkillsAgentHook.builder().skillRegistry(registry).build();
    }
}
