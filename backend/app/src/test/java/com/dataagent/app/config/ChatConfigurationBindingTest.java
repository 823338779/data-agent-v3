package com.dataagent.app.config;

import com.dataagent.model.config.ModelApiProtocol;
import com.dataagent.model.config.ChatProperties;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import static org.junit.jupiter.api.Assertions.*;

class ChatConfigurationBindingTest {
    @Test void nestedProviderAndSummaryKeepOriginalBindingKeys() {
        Map<String, String> values = Map.ofEntries(
                Map.entry("app.chat.provider", "openrouter"),
                Map.entry("app.chat.model", "chat-override"),
                Map.entry("app.chat.reasoning-effort", "high"),
                Map.entry("app.chat.providers.openrouter.protocol", "chat-completions"),
                Map.entry("app.chat.providers.openrouter.base-url", "https://model.example/v1"),
                Map.entry("app.chat.providers.openrouter.api-key", "test-key"),
                Map.entry("app.chat.providers.openrouter.model", "provider-default"),
                Map.entry("app.chat.summary.provider", "openrouter"),
                Map.entry("app.chat.summary.model", "summary-model"),
                Map.entry("app.chat.summary.reasoning-effort", "low"),
                Map.entry("app.chat.summary.max-tokens", "4096"));
        ChatProperties properties = new Binder(new MapConfigurationPropertySource(values))
                .bind("app.chat", ChatProperties.class).orElseThrow(() -> new AssertionError("binding missing"));
        assertEquals("chat-override", properties.chatEndpoint().model());
        OpenAiChatOptions options = (OpenAiChatOptions) new ChatConfiguration().chatModel(properties).getOptions();
        assertEquals("high", options.getReasoningEffort());
        assertEquals("provider-default", properties.getProviders().get("openrouter").model());
        assertEquals("summary-model", properties.summaryEndpoint().model());
        assertEquals("low", properties.getSummary().getReasoningEffort());
        assertEquals(4096, properties.getSummary().getMaxTokens());
        assertEquals(ModelApiProtocol.CHAT_COMPLETIONS, properties.chatEndpoint().protocol());
    }
}
