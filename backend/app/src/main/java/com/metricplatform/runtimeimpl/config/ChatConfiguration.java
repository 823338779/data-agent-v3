package com.metricplatform.runtimeimpl.config;

import java.time.Duration;

import com.metricplatform.runtimeimpl.api.ChatService;
import com.metricplatform.runtimeimpl.persistence.MemorySaver;
import com.metricplatform.runtimeimpl.persistence.Saver;

import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.openai.responses.OpenAiResponsesChatModel;
import org.springframework.ai.openai.responses.OpenAiResponsesChatOptions;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Fallback;
import org.springframework.context.annotation.Profile;

/**
 * 模型未配置时仍启动 API，由配置端点解释缺失项。
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ChatProperties.class)
public class ChatConfiguration {

    @Bean
    @Profile("memory")
    @Fallback
    MemorySaver memorySaver() {
        return new MemorySaver();
    }

    @Bean
    @DependsOnDatabaseInitialization
    ChatService chatService(ChatProperties properties, ObjectProvider<ChatModel> models, Saver saver) {
        ChatModel model = models.getIfAvailable();
        if (model == null && properties.configured()) {
            // 模型请求统一走 Responses；历史、工具调度及浏览器 SSE 仍由本工程管理。
            model = OpenAiResponsesChatModel.builder().options(OpenAiResponsesChatOptions.builder()
                    .baseUrl(properties.baseUrl()).apiKey(properties.apiKey()).model(properties.model())
                    .timeout(Duration.ofSeconds(60)).maxRetries(0).build()).build();
        }
        // 迁移后、对话服务对外可用前，收尾上一个单实例留下的活动运行。
        saver.interruptActive();
        return new ChatService(properties, model, saver);
    }
}
