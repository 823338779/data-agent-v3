package com.dataagent.app.knowledge;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.util.Assert;
import org.springframework.util.StringUtils;

/** 调用 OpenRouter OpenAI 兼容 /embeddings 端点，显式限定返回向量维度。 */
public class OpenRouterEmbeddingClient implements EmbeddingClient {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private final HttpClient httpClient;
    private final URI embeddingsUri;
    private final String apiKey;
    private final String model;
    private final int dimensions;
    private final Duration timeout;
    private final int batchSize;

    public OpenRouterEmbeddingClient(String baseUrl, String apiKey, String model, int dimensions,
            Duration timeout, int batchSize) {
        Assert.hasText(baseUrl, "Embedding base-url 不能为空");
        Assert.hasText(model, "Embedding model 不能为空");
        Assert.isTrue(dimensions > 0, "Embedding dimensions 必须大于 0");
        Assert.isTrue(batchSize > 0, "Embedding batchSize 必须大于 0");
        String normalizedBase = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.embeddingsUri = URI.create(normalizedBase + "/embeddings");
        this.apiKey = apiKey;
        this.model = model;
        this.dimensions = dimensions;
        this.timeout = timeout;
        this.batchSize = batchSize;
        this.httpClient = HttpClient.newBuilder().connectTimeout(timeout).build();
    }

    @Override
    public List<float[]> embed(List<String> inputs) {
        if (inputs == null || inputs.isEmpty()) {
            return List.of();
        }
        if (!StringUtils.hasText(apiKey)) {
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
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", model);
        payload.put("input", batch);
        payload.put("dimensions", dimensions);
        try {
            String requestBody = OBJECT_MAPPER.writeValueAsString(payload);
            HttpRequest request = HttpRequest.newBuilder(embeddingsUri)
                    .timeout(timeout)
                    .header("Authorization", "Bearer " + apiKey)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(requestBody, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new IllegalStateException("Embedding 请求失败，HTTP " + response.statusCode() + ": " + response.body());
            }
            JsonNode root = OBJECT_MAPPER.readTree(response.body());
            JsonNode data = root.get("data");
            if (data == null || !data.isArray() || data.size() != batch.size()) {
                throw new IllegalStateException("Embedding 响应条数与请求不匹配");
            }
            float[][] ordered = new float[batch.size()][];
            for (JsonNode item : data) {
                int index = item.get("index").asInt();
                JsonNode vectorNode = item.get("embedding");
                if (vectorNode == null || !vectorNode.isArray() || vectorNode.size() != dimensions) {
                    int actual = vectorNode == null ? 0 : vectorNode.size();
                    throw new IllegalStateException("Embedding 返回维度异常，期望 " + dimensions + "，实际 " + actual);
                }
                float[] vector = new float[dimensions];
                for (int i = 0; i < dimensions; i++) {
                    vector[i] = (float) vectorNode.get(i).asDouble();
                }
                ordered[index] = vector;
            }
            List<float[]> result = new ArrayList<>(batch.size());
            for (float[] vector : ordered) {
                if (vector == null) {
                    throw new IllegalStateException("Embedding 响应缺少部分索引结果");
                }
                result.add(vector);
            }
            return result;
        } catch (IOException | InterruptedException failure) {
            if (failure instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new IllegalStateException("调用 Embedding 服务失败：" + failure.getMessage(), failure);
        }
    }
}
