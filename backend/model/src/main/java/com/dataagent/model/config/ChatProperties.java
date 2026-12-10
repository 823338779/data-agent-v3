package com.dataagent.model.config;

import java.util.HashMap;
import java.util.Map;

import lombok.Data;
import lombok.NoArgsConstructor;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.NestedConfigurationProperty;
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
    @NestedConfigurationProperty
    private final SummaryModelProperties summary = new SummaryModelProperties();
    private final Map<String, ModelEndpoint> providers = new HashMap<>(Map.of(
            "openai", new ModelEndpoint(ModelApiProtocol.RESPONSES, null, null, null),
            "openrouter", new ModelEndpoint(ModelApiProtocol.CHAT_COMPLETIONS, null, null, null)));

    public ChatProperties(String baseUrl, String apiKey, String model, int maxIterations) {
        this.baseUrl = baseUrl;
        this.apiKey = apiKey;
        this.model = model;
        this.maxIterations = maxIterations;
    }

    public enum ModelApiProtocol { RESPONSES, CHAT_COMPLETIONS }

    public record ModelEndpoint(ModelApiProtocol protocol, String baseUrl, String apiKey, String model) {
        public boolean configured() {
            return StringUtils.hasText(apiKey) && StringUtils.hasText(model);
        }

        @Override
        public String toString() {
            return "ModelEndpoint[protocol=" + protocol + ", baseUrl=" + baseUrl + ", model=" + model + "]";
        }
    }

    public ModelEndpoint chatEndpoint() {
        return resolve(provider, baseUrl, apiKey, model);
    }

    public ModelEndpoint summaryEndpoint() {
        return resolve(summary.providerName(), summary.getBaseUrl(), summary.getApiKey(), summary.getModel());
    }

    private ModelEndpoint resolve(String providerName, String modelBaseUrl, String apiKeyOverride, String modelName) {
        ModelEndpoint providerEndpoint = providers.get(providerName);
        Assert.notNull(providerEndpoint, () -> "未配置 LLM provider：" + providerName + "。请检查 app.chat.providers");
        return new ModelEndpoint(providerEndpoint.protocol(), StringUtils.hasText(modelBaseUrl) ? modelBaseUrl : providerEndpoint.baseUrl(),
                StringUtils.hasText(apiKeyOverride) ? apiKeyOverride : providerEndpoint.apiKey(),
                StringUtils.hasText(modelName) ? modelName : providerEndpoint.model());
    }

    public boolean configured() {
        return chatEndpoint().configured();
    }

    @Override
    public String toString() {
        return "ChatProperties[provider=" + provider + ", model=" + model + ", maxIterations=" + maxIterations + "]";
    }
}
