package com.dataagent.model.config;

import lombok.Data;
import lombok.ToString;

import org.springframework.util.StringUtils;

/** 上下文压缩模型的配置，对应 app.chat.summary。 */
@Data
public class SummaryModelProperties {
    private String provider;
    private String baseUrl;
    private String model;
    private String reasoningEffort;
    @ToString.Exclude
    private String apiKey;
    private int maxTokens;

    public String providerName() {
        return StringUtils.hasText(provider) ? provider : "openrouter";
    }

    public boolean explicitlyConfigured() {
        return StringUtils.hasText(provider) || StringUtils.hasText(model)
                || StringUtils.hasText(baseUrl) || StringUtils.hasText(apiKey);
    }
}
