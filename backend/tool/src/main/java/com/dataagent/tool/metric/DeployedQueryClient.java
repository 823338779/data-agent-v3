package com.dataagent.tool.metric;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;
import java.util.function.Predicate;

/** 面向指标平台已部署构建的共享查询客户端。 */
public class DeployedQueryClient {

    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(60);
    public static final JsonMapper JSON_MAPPER = JsonMapper.builder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .build();

    private final HttpClient httpClient;
    private final String platformUrl;

    public DeployedQueryClient(String platformUrl) {
        this.platformUrl = platformUrl;
        this.httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    }

    public JsonNode resolveDeployedAsset(UUID environmentId, UUID expectedBuildId, String kind,
            Predicate<JsonNode> matchesTarget, String platformToken) {
        String envIdText = environmentId.toString();
        JsonNode assets = JSON_MAPPER.readTree(sendString(request("/api/v1/assets", platformToken, DEFAULT_TIMEOUT).GET().build()));
        String buildId = null;
        JsonNode deployedAsset = null;
        for (JsonNode asset : assets) {
            if (!envIdText.equals(asset.at("/target/environmentId").asString())
                    || !kind.equals(asset.path("kind").asString())
                    || !matchesTarget.test(asset.path("target"))) {
                continue;
            }
            String candidateBuildId = asset.path("buildId").asString();
            if (buildId != null && !buildId.equals(candidateBuildId)) {
                throw new IllegalArgumentException("该环境包含多个匹配构建，请核对部署目标。");
            }
            buildId = candidateBuildId;
            deployedAsset = asset;
        }
        if (expectedBuildId != null && !expectedBuildId.toString().equals(buildId)) {
            throw new IllegalArgumentException("DEPLOYMENT_CHANGED：环境的构建已切换。");
        }
        if (deployedAsset == null) {
            throw new IllegalArgumentException("该环境没有匹配的已发布资产。");
        }
        return deployedAsset;
    }

    public ObjectNode executeJson(JsonNode deployedAsset, String endpoint, ObjectNode arguments, String platformToken) {
        String buildId = deployedAsset.path("buildId").asString();
        String body = JSON_MAPPER.writeValueAsString(arguments);
        HttpRequest post = request("/api/dbt/builds/" + UUID.fromString(buildId) + endpoint, platformToken, DEFAULT_TIMEOUT)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        ObjectNode result = (ObjectNode) JSON_MAPPER.readTree(sendString(post));
        if (!buildId.equals(result.path("buildId").asString())) {
            throw new IllegalArgumentException("平台回执的构建与查询目标不一致。");
        }
        verifyActiveDeployment(deployedAsset, buildId, platformToken);
        return result;
    }

    private void verifyActiveDeployment(JsonNode deployedAsset, String buildId, String platformToken) {
        JsonNode target = deployedAsset.path("target");
        String deploymentPath = "/api/dbt/deployments/current?environmentId=" + UUID.fromString(target.path("environmentId").asString())
                + "&repository=" + URLEncoder.encode(target.path("repository").asString(), StandardCharsets.UTF_8)
                + "&branchName=" + URLEncoder.encode(target.path("branchName").asString(), StandardCharsets.UTF_8);
        JsonNode current = JSON_MAPPER.readTree(sendString(request(deploymentPath, platformToken, DEFAULT_TIMEOUT).GET().build()));
        if (!buildId.equals(current.path("activeBuildId").asString())) {
            throw new IllegalArgumentException("DEPLOYMENT_CHANGED：查询期间生效构建已切换，请重新查询。");
        }
    }

    private String sendString(HttpRequest request) {
        try {
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() == 200) {
                return response.body();
            }
            throw statusException(response.statusCode(), response.body());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("查询已中断。", interrupted);
        } catch (IOException failure) {
            throw new IllegalStateException("无法连接指标平台，请检查服务地址和连接状态。", failure);
        }
    }

    private RuntimeException statusException(int statusCode, String body) {
        return switch (statusCode) {
            case 401 -> new IllegalArgumentException("指标平台拒绝了令牌，请在账号设置中更换。");
            case 403 -> new IllegalArgumentException("当前平台账号无权执行该查询。");
            case 410 -> new IllegalArgumentException("DEPLOYMENT_CHANGED：部署版本已失效，请重新查询。");
            default -> new IllegalStateException("指标平台查询失败（HTTP " + statusCode + "）：" + body);
        };
    }

    private HttpRequest.Builder request(String path, String platformToken, Duration timeout) {
        return HttpRequest.newBuilder(URI.create(platformUrl).resolve(path))
                .timeout(timeout)
                .header("Authorization", "Bearer " + platformToken)
                .header("Accept", "application/json");
    }
}
