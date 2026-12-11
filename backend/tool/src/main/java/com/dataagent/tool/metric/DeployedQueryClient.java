package com.dataagent.tool.metric;

import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Predicate;

/** 面向指标平台已部署构建的共享查询客户端，同时支持普通同步 JSON 查询与全量流式读取。 */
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

    public record ColumnMetadata(String name, String type) {
    }

    public interface RowStreamConsumer {
        void onColumns(List<ColumnMetadata> columns) throws IOException;

        void onRow(List<String> values) throws IOException;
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

    public void streamQueryRows(UUID buildId, String endpoint, ObjectNode body, String platformToken,
            Duration readTimeout, RowStreamConsumer consumer) throws IOException {
        String payload = JSON_MAPPER.writeValueAsString(body);
        HttpRequest post = request("/api/dbt/builds/" + buildId + endpoint, platformToken, readTimeout)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(payload))
                .build();
        HttpResponse<InputStream> response;
        try {
            response = httpClient.send(post, HttpResponse.BodyHandlers.ofInputStream());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("全量查询已中断。", interrupted);
        }
        try (InputStream responseStream = response.body()) {
            if (response.statusCode() != 200) {
                String errorBody = new String(responseStream.readAllBytes(), StandardCharsets.UTF_8);
                throw statusException(response.statusCode(), errorBody);
            }
            parseStreamingResponse(responseStream, consumer);
        }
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

    public static void resolveMetricDimensionPaths(ObjectNode query, String buildId) {
        Set<String> metrics = new TreeSet<>();
        for (JsonNode metric : query.path("metrics")) {
            metrics.add(metric.asString());
        }
        Map<String, String> dimensionOptionIdsByPath = new HashMap<>();
        for (JsonNode group : query.path("groupBy")) {
            if (group.has("bindings")) {
                for (Map.Entry<String, JsonNode> binding : group.path("bindings").properties()) {
                    resolveMetricDimension(binding.getValue(), buildId, List.of(binding.getKey()));
                }
            } else if (group.has("dimension")) {
                String path = group.get("dimension").asString();
                dimensionOptionIdsByPath.put(path, resolveMetricDimension(group, buildId, metrics));
            }
        }
        for (JsonNode filter : query.path("filters")) {
            resolveMetricDimension(filter, buildId, metrics);
        }
        for (JsonNode sort : query.path("orderBy")) {
            String dimensionOptionId = dimensionOptionIdsByPath.get(sort.path("fieldId").asString());
            if (dimensionOptionId != null) {
                ((ObjectNode) sort).put("fieldId", dimensionOptionId);
            }
        }
    }

    private static String resolveMetricDimension(JsonNode selection, String buildId, Collection<String> metrics) {
        if (!selection.has("dimension")) {
            return null;
        }
        ObjectNode item = (ObjectNode) selection;
        String path = item.remove("dimension").asString();
        byte[] dimensionIdentityBytes = JSON_MAPPER.writeValueAsBytes(List.of(buildId, metrics, path));
        try {
            String dimensionOptionId = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(dimensionIdentityBytes));
            item.put("optionId", dimensionOptionId);
            return dimensionOptionId;
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static void parseStreamingResponse(InputStream stream, RowStreamConsumer consumer) throws IOException {
        List<ColumnMetadata> columns = new ArrayList<>();
        boolean columnsEmitted = false;
        try (JsonParser parser = JSON_MAPPER.createParser(stream)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) {
                throw new IllegalStateException("指标平台返回的查询响应不是 JSON 对象。");
            }
            while (parser.nextToken() != JsonToken.END_OBJECT) {
                String fieldName = parser.currentName();
                JsonToken valueToken = parser.nextToken();
                if ("columns".equals(fieldName) && valueToken == JsonToken.START_ARRAY) {
                    parseColumns(parser, columns);
                    consumer.onColumns(List.copyOf(columns));
                    columnsEmitted = true;
                } else if ("rows".equals(fieldName) && valueToken == JsonToken.START_ARRAY) {
                    parseRows(parser, columns, columnsEmitted, consumer);
                } else {
                    parser.skipChildren();
                }
            }
        }
    }

    private static void parseColumns(JsonParser parser, List<ColumnMetadata> columns) throws IOException {
        while (parser.nextToken() != JsonToken.END_ARRAY) {
            JsonToken token = parser.currentToken();
            if (token == JsonToken.VALUE_STRING) {
                columns.add(new ColumnMetadata(parser.getString(), "STRING"));
            } else if (token == JsonToken.START_OBJECT) {
                String name = null;
                String type = "STRING";
                while (parser.nextToken() != JsonToken.END_OBJECT) {
                    String prop = parser.currentName();
                    JsonToken propToken = parser.nextToken();
                    if ("name".equals(prop) && propToken == JsonToken.VALUE_STRING) {
                        name = parser.getString();
                    } else if ("type".equals(prop) && propToken == JsonToken.VALUE_STRING) {
                        type = parser.getString();
                    } else {
                        parser.skipChildren();
                    }
                }
                if (name != null) {
                    columns.add(new ColumnMetadata(name, type));
                }
            } else {
                parser.skipChildren();
            }
        }
    }

    private static void parseRows(JsonParser parser, List<ColumnMetadata> columns, boolean columnsEmitted,
            RowStreamConsumer consumer) throws IOException {
        boolean emitted = columnsEmitted;
        while (parser.nextToken() != JsonToken.END_ARRAY) {
            JsonToken rowToken = parser.currentToken();
            if (rowToken == JsonToken.START_ARRAY) {
                List<String> values = new ArrayList<>(Math.max(columns.size(), 8));
                while (parser.nextToken() != JsonToken.END_ARRAY) {
                    values.add(readScalarAsString(parser));
                }
                if (!emitted) {
                    List<ColumnMetadata> inferred = new ArrayList<>(values.size());
                    for (int index = 0; index < values.size(); index++) {
                        inferred.add(new ColumnMetadata("col_" + (index + 1), "STRING"));
                    }
                    consumer.onColumns(inferred);
                    emitted = true;
                }
                consumer.onRow(values);
            } else if (rowToken == JsonToken.START_OBJECT) {
                Map<String, String> byKey = new HashMap<>();
                List<String> keys = new ArrayList<>();
                while (parser.nextToken() != JsonToken.END_OBJECT) {
                    String key = parser.currentName();
                    parser.nextToken();
                    keys.add(key);
                    byKey.put(key, readScalarAsString(parser));
                }
                if (!emitted) {
                    List<ColumnMetadata> inferred = new ArrayList<>(keys.size());
                    for (String key : keys) {
                        inferred.add(new ColumnMetadata(key, "STRING"));
                    }
                    columns.addAll(inferred);
                    consumer.onColumns(inferred);
                    emitted = true;
                }
                List<String> alignedValues = new ArrayList<>(columns.size());
                for (ColumnMetadata col : columns) {
                    alignedValues.add(byKey.get(col.name()));
                }
                consumer.onRow(alignedValues);
            } else {
                parser.skipChildren();
            }
        }
    }

    private static String readScalarAsString(JsonParser parser) throws IOException {
        JsonToken token = parser.currentToken();
        if (token == JsonToken.VALUE_NULL) {
            return null;
        }
        if (token == JsonToken.VALUE_STRING) {
            return parser.getString();
        }
        if (token == JsonToken.VALUE_NUMBER_INT || token == JsonToken.VALUE_NUMBER_FLOAT) {
            return parser.getValueAsString();
        }
        if (token == JsonToken.VALUE_TRUE || token == JsonToken.VALUE_FALSE) {
            return Boolean.toString(parser.getBooleanValue());
        }
        return JSON_MAPPER.readTree(parser).toString();
    }
}
