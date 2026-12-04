package com.metricplatform.runtimeimpl.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.StringUtils;

/**
 * 真实模型连接配置，仅在服务端使用密钥。
 */
@ConfigurationProperties("app.chat")
public record ChatProperties(String baseUrl, String apiKey, String model, int maxIterations) {

    public boolean configured() {
        return StringUtils.hasText(this.apiKey) && StringUtils.hasText(this.model);
    }

    @Override
    public String toString() {
        return "ChatProperties[baseUrl=" + this.baseUrl + ", model=" + this.model
                + ", maxIterations=" + this.maxIterations + ", configured=" + configured() + "]";
    }
}
