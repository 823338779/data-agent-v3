package com.dataagent.tool.metric;

import com.dataagent.model.account.AccountToolContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collection;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Function;

/** 用当前用户的平台身份查询已部署的 dbt 指标。 */
public final class QueryMetricsTool extends AbstractDeployedQueryTool {
    public QueryMetricsTool(String platformUrl, Function<UUID, String> platformTokenProvider) throws IOException {
        super("query_metrics", "通过指标平台查询目标环境已部署的 dbt 语义指标。使用 dbt 指标的查询名，"
                + "分组和筛选传入从 Git 仓库 YAML 模型推导的 MetricFlow 维度路径，工具按生效构建转换。"
                + "QUERY 返回行列，EXPLAIN 返回 SQL，不是查询结果。续查时把 scope.buildId 传入 expectedBuildId。"
                + "权限拒绝或维度尚未核实时，不改用 query_sql 代替。",
                "query-metrics.schema.json", platformUrl, platformTokenProvider);
    }

    @Override
    String query(ObjectNode arguments, String platformToken, AccountToolContext account) {
        JsonNode deployedAsset = deployedAsset(arguments, platformToken, "METRIC", target -> true);
        String buildId = deployedAsset.path("buildId").asString();
        if (!arguments.has("mode")) arguments.put("mode", "QUERY");
        if (!arguments.has("limit")) arguments.put("limit", 1000);
        if (!Set.of("QUERY", "EXPLAIN", "FULL_QUERY").contains(arguments.path("mode").asString())) {
            throw error("指标查询模式须为 QUERY、EXPLAIN 或 FULL_QUERY。");
        }
        if ("FULL_QUERY".equals(arguments.path("mode").asString())) {
            throw error("FULL_QUERY 全量结果不直接返回给对话上下文，请调用 export_excel 提交异步导出与沙箱排版任务。");
        }
        JsonNode limit = arguments.path("limit");
        if (!limit.isMissingNode() && (!limit.isIntegralNumber() || !limit.canConvertToInt()
                || limit.intValue() < 1 || limit.intValue() > MAX_PREVIEW_LIMIT)) {
            throw error("limit 须为 1 到 " + MAX_PREVIEW_LIMIT + " 的整数。");
        }
        resolveDimensionPaths(arguments, buildId);
        ObjectNode result = submit(deployedAsset, "/queries", arguments, platformToken);
        String environmentId = deployedAsset.at("/target/environmentId").asString();
        result.putObject("scope").put("environmentId", environmentId).put("environmentName", deployedAsset.path("environmentName").asString())
                .put("buildId", buildId).set("businessTimezone", result.path("businessTimezone"));
        return JSON_MAPPER.writeValueAsString(result);
    }

    private void resolveDimensionPaths(ObjectNode query, String buildId) {
        Set<String> metrics = new TreeSet<>();
        for (JsonNode metric : query.path("metrics")) metrics.add(metric.asString());
        Map<String, String> dimensionOptionIdsByPath = new HashMap<>();
        for (JsonNode group : query.path("groupBy")) {
            if (group.has("bindings")) {
                for (Map.Entry<String, JsonNode> binding : group.path("bindings").properties()) {
                    resolveDimension(binding.getValue(), buildId, List.of(binding.getKey()));
                }
            } else if (group.has("dimension")) {
                String path = group.get("dimension").asString();
                dimensionOptionIdsByPath.put(path, resolveDimension(group, buildId, metrics));
            }
        }
        for (JsonNode filter : query.path("filters")) resolveDimension(filter, buildId, metrics);
        for (JsonNode sort : query.path("orderBy")) {
            String dimensionOptionId = dimensionOptionIdsByPath.get(sort.path("fieldId").asString());
            if (dimensionOptionId != null) ((ObjectNode) sort).put("fieldId", dimensionOptionId);
        }
    }

    private String resolveDimension(JsonNode selection, String buildId, Collection<String> metrics) {
        if (!selection.has("dimension")) return null;
        ObjectNode item = (ObjectNode) selection;
        String path = item.remove("dimension").asString();
        // 与 MetricFlow resolve_dimensions 一致：紧凑 JSON [构建, 排序去重的指标名, 原生维度路径]。
        byte[] dimensionIdentityBytes = JSON_MAPPER.writeValueAsBytes(List.of(buildId, metrics, path));
        try {
            String dimensionOptionId = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(dimensionIdentityBytes));
            item.put("optionId", dimensionOptionId);
            return dimensionOptionId;
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }

}
