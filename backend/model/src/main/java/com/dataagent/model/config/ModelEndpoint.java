package com.dataagent.model.config;

import org.springframework.util.StringUtils;

public record ModelEndpoint(ModelApiProtocol protocol, String baseUrl, String apiKey, String model) {
    public boolean configured() {
        return StringUtils.hasText(apiKey) && StringUtils.hasText(model);
    }

    @Override
    public String toString() {
        return "ModelEndpoint[protocol=" + protocol + ", baseUrl=" + baseUrl + ", model=" + model + "]";
    }
}
