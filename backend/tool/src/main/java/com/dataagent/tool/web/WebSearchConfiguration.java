package com.dataagent.tool.web;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.PropertySource;

@Configuration(proxyBeanMethods = false)
@PropertySource("classpath:web-search.properties")
class WebSearchConfiguration {

    @Bean
    @ConditionalOnProperty(prefix = "app.web-search", name = "enabled", havingValue = "true")
    WebSearchTool webSearchTool(@Value("${app.web-search.provider}") String providerName,
            @Value("${app.web-search.tavily-api-key}") String tavilyKey,
            @Value("${app.web-search.anysearch-api-key}") String anySearchKey) {
        WebSearchProvider provider = WebSearchProvider.configured(providerName);
        String apiKey = provider == WebSearchProvider.TAVILY ? tavilyKey : anySearchKey;
        return new WebSearchTool(provider, apiKey, provider.endpoint);
    }
}
