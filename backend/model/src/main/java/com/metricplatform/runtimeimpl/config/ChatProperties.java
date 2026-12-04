package com.metricplatform.runtimeimpl.config;

import java.util.HashMap;
import java.util.Map;

import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.ToString;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.Assert;
import org.springframework.util.StringUtils;

/** 模型客户端的服务端配置，对应 app.chat 配置前缀。 */
@ConfigurationProperties("app.chat")
@Data
@NoArgsConstructor
public class ChatProperties {
    private String provider = "openai";
    /** 可单独覆盖对话模型的连接地址及密钥。 */
    private String baseUrl;
    /** 服务端访问模型的凭据，配置摘要和日志均省略此值。 */
    private String apiKey;
    /** 模型提供方识别的模型名称。 */
    private String model;
    /** 同一次提问最多允许发出的模型请求数。 */
    private int maxIterations;
    private final SummaryModel summary = new SummaryModel();
    private final Map<String, ModelEndpoint> providers = new HashMap<>(Map.of(
            "openai", new ModelEndpoint(Protocol.RESPONSES, null, null, null),
            "openrouter", new ModelEndpoint(Protocol.CHAT_COMPLETIONS, null, null, null)));

    public ChatProperties(String baseUrl, String apiKey, String model, int maxIterations) {
        this.baseUrl = baseUrl;
        this.apiKey = apiKey;
        this.model = model;
        this.maxIterations = maxIterations;
    }

    public enum Protocol { RESPONSES, CHAT_COMPLETIONS }

    public record ModelEndpoint(Protocol protocol, String baseUrl, String apiKey, String model) {
        public boolean configured() {
            return StringUtils.hasText(apiKey) && StringUtils.hasText(model);
        }

        @Override
        public String toString() {
            return "ModelEndpoint[protocol=" + protocol + ", baseUrl=" + baseUrl + ", model=" + model + "]";
        }
    }

    @Data
    public static class SummaryModel {
        private String provider;
        private String baseUrl;
        private String model;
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

    public ModelEndpoint chatEndpoint() {
        return resolve(provider, baseUrl, apiKey, model);
    }

    public ModelEndpoint summaryEndpoint() {
        return resolve(summary.providerName(), summary.baseUrl, summary.apiKey, summary.model);
    }

    private ModelEndpoint resolve(String name, String url, String key, String modelName) {
        var defaults = providers.get(name);
        Assert.notNull(defaults, () -> "未配置 LLM provider：" + name + "。请检查 app.chat.providers");
        return new ModelEndpoint(defaults.protocol(), StringUtils.hasText(url) ? url : defaults.baseUrl(),
                StringUtils.hasText(key) ? key : defaults.apiKey(),
                StringUtils.hasText(modelName) ? modelName : defaults.model());
    }

    public boolean configured() {
        return chatEndpoint().configured();
    }

    @Override
    public String toString() {
        return "ChatProperties[provider=" + provider + ", model=" + model + ", maxIterations=" + maxIterations + "]";
    }
}
