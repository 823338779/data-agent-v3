package com.metricplatform.runtimeimpl.config;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.StringUtils;

/** 模型客户端的服务端配置，对应 app.chat 配置前缀。 */
@ConfigurationProperties("app.chat")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ChatProperties {
    /** 模型提供方的 Responses API 根地址。 */
    private String baseUrl;
    /** 服务端访问模型的凭据，配置摘要和日志均省略此值。 */
    private String apiKey;
    /** 模型提供方识别的模型名称。 */
    private String model;
    /** 同一次提问最多允许发出的模型请求数。 */
    private int maxIterations;

    public boolean configured() {
        return StringUtils.hasText(this.apiKey) && StringUtils.hasText(this.model);
    }

    @Override
    public String toString() {
        return "ChatProperties[baseUrl=" + this.baseUrl + ", model=" + this.model
                + ", maxIterations=" + this.maxIterations + ", configured=" + configured() + "]";
    }
}
