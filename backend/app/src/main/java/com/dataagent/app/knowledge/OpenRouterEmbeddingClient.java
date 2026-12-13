package com.dataagent.app.knowledge;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import com.dataagent.app.config.RagProperties;
import com.openai.errors.OpenAIException;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.openai.OpenAiEmbeddingModel;
import org.springframework.ai.openai.OpenAiEmbeddingOptions;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.util.Assert;
import org.springframework.util.StringUtils;

/** 通过 Spring AI 分批调用 OpenRouter，按输入顺序返回指定维度的向量。 */
@Component("embeddingClient")
@ConditionalOnProperty(prefix = "app.rag", name = "enabled", havingValue = "true", matchIfMissing = true)
public class OpenRouterEmbeddingClient implements EmbeddingClient {

    private final EmbeddingModel embeddingModel;
    private final int dimensions;
    private final int batchSize;

    @Autowired
    public OpenRouterEmbeddingClient(RagProperties properties) {
        this(properties.getEmbedding().getBaseUrl(),
                properties.getEmbedding().getApiKey(),
                properties.getEmbedding().getModel(),
                properties.getEmbedding().getDimensions(),
                Duration.ofSeconds(properties.getEmbedding().getTimeoutSeconds()),
                properties.getEmbedding().getBatchSize());
    }

    public OpenRouterEmbeddingClient(String baseUrl, String apiKey, String model, int dimensions,
            Duration timeout, int batchSize) {
        Assert.hasText(baseUrl, "Embedding base-url 不能为空");
        Assert.hasText(model, "Embedding model 不能为空");
        Assert.isTrue(dimensions > 0, "Embedding dimensions 必须大于 0");
        Assert.isTrue(batchSize > 0, "Embedding batchSize 必须大于 0");
        this.dimensions = dimensions;
        this.batchSize = batchSize;

        // 未配置密钥时允许应用启动，实际向量化时再提示缺少配置。
        if (!StringUtils.hasText(apiKey)) {
            this.embeddingModel = null;
            return;
        }
        OpenAiEmbeddingOptions options = OpenAiEmbeddingOptions.builder()
                .baseUrl(baseUrl)
                .apiKey(apiKey)
                .model(model)
                .dimensions(dimensions)
                .encodingFormat(OpenAiEmbeddingOptions.EncodingFormat.FLOAT)
                .timeout(timeout)
                .maxRetries(0)
                .build();
        this.embeddingModel = OpenAiEmbeddingModel.builder().options(options).build();
    }

    @Override
    public List<float[]> embedDocuments(List<String> documents) {
        return embed(documents.stream().map(text -> "passage: " + text).toList());
    }

    @Override
    public List<float[]> embedQueries(List<String> queries) {
        return embed(queries.stream().map(text -> "query: " + text).toList());
    }

    @Override
    public List<float[]> embed(List<String> inputs) {
        if (inputs == null || inputs.isEmpty()) {
            return List.of();
        }
        if (embeddingModel == null) {
            throw new IllegalStateException("未配置 Embedding API Key（OPENROUTER_API_KEY 或 RAG_EMBEDDING_API_KEY）");
        }
        List<float[]> allVectors = new ArrayList<>(inputs.size());
        for (int start = 0; start < inputs.size(); start += batchSize) {
            int end = Math.min(start + batchSize, inputs.size());
            allVectors.addAll(embedBatch(inputs.subList(start, end)));
        }
        return allVectors;
    }

    private List<float[]> embedBatch(List<String> batch) {
        List<Embedding> results;
        try {
            results = embeddingModel.embedForResponse(batch).getResults();
        } catch (OpenAIException failure) {
            throw new IllegalStateException("调用 Embedding 服务失败：" + failure.getMessage(), failure);
        }
        if (results.size() != batch.size()) {
            throw new IllegalStateException("Embedding 响应条数与请求不匹配");
        }
        // OpenRouter 可能乱序返回，按批次内的 index 将向量对应到原始文本。
        float[][] ordered = new float[batch.size()][];
        for (Embedding result : results) {
            float[] vector = result.getOutput();
            if (vector.length != dimensions) {
                throw new IllegalStateException("Embedding 返回维度异常，期望 " + dimensions + "，实际 " + vector.length);
            }
            ordered[result.getIndex()] = vector;
        }
        List<float[]> vectors = Arrays.asList(ordered);
        if (vectors.contains(null)) {
            throw new IllegalStateException("Embedding 响应缺少部分索引结果");
        }
        return vectors;
    }
}
