package com.metricplatform.runtimeimpl.config;

import java.time.Duration;

import com.metricplatform.runtimeimpl.api.ChatService;

import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.openai.responses.OpenAiResponsesChatModel;
import org.springframework.ai.openai.responses.OpenAiResponsesChatOptions;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 模型未配置时仍启动 API，由配置端点解释缺失项。
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ChatProperties.class)
public class ChatConfiguration {

    @Bean
    ChatService chatService(ChatProperties properties, ObjectProvider<ChatModel> models) {
        ChatModel model = models.getIfAvailable();
        if (model == null && properties.configured()) {
            // 模型请求统一走 Responses；历史、工具调度及浏览器 SSE 仍由本工程管理。
            model = OpenAiResponsesChatModel.builder().options(OpenAiResponsesChatOptions.builder()
                    .baseUrl(properties.baseUrl()).apiKey(properties.apiKey()).model(properties.model())
                    .timeout(Duration.ofSeconds(60)).maxRetries(0).build()).build();
        }
        return new ChatService(properties, model);
    }
}
