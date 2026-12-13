package com.dataagent.app.config;

import lombok.Getter;
import lombok.Setter;

/** OpenRouter Embedding 模型配置。 */
@Getter
@Setter
public class RagEmbeddingProperties {
    private String baseUrl = "https://openrouter.ai/api/v1";
    private String apiKey = "";
    private final String model = "nvidia/nemotron-3.5-embed-1b";
    private int dimensions = 1024;
    private int batchSize = 16;
    private int timeoutSeconds = 30;
}
