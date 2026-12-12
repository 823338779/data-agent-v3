package com.dataagent.tool.metric;

import com.dataagent.model.metric.MetricFilter;
import com.dataagent.model.metric.MetricGroup;
import com.dataagent.model.metric.MetricOrder;
import com.dataagent.model.metric.QueryMetricsArguments;
import com.dataagent.model.metric.QueryMetricsResponse;
import com.dataagent.model.metric.QueryScope;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.util.json.schema.JsonSchemaGenerator;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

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
public final class QueryMetricsTool extends AbstractDeployedQueryTool<QueryMetricsArguments, QueryMetricsResponse> {
    private static final ToolDefinition DEFINITION = ToolDefinition.builder().name("query_metrics")
            .description("通过指标平台查询目标环境已部署的 dbt 语义指标。工具按生效构建转换维度路径。权限拒绝或维度尚未核实时，不改用 query_sql 代替。")
            .inputSchema(inputSchema()).build();

    public QueryMetricsTool(String platformUrl, Function<UUID, String> platformTokenProvider) {
        super(DEFINITION, platformUrl, platformTokenProvider);
    }

    private static String inputSchema() {
        ObjectNode schema = JSON_MAPPER.readTree(JsonSchemaGenerator.generateForType(QueryMetricsArguments.class)).asObject();
        schema.at("/properties/limit").asObject().put("default", DEFAULT_LIMIT);
        // bindings 的键是指标查询名，值与共享维度采用同一结构。
        JsonNode groups = schema.at("/properties/groupBy/items/oneOf");
        groups.at("/1/properties/bindings").asObject().set("additionalProperties", groups.get(0));

        // 筛选值的形状取决于同一条条件的 operator。
        ObjectNode filter = schema.at("/properties/filters/items").asObject();
        filter.putObject("if").putObject("properties").putObject("operator").put("const", "IN");
        ObjectNode values = filter.putObject("then").putObject("properties").putObject("value");
        values.put("type", "array").put("minItems", 1).put("maxItems", 100);
        ObjectNode scalar = values.putObject("items");
        scalar.putArray("type").add("string").add("number").add("boolean");
        filter.putObject("else").putObject("properties").set("value", scalar);
        return schema.toString();
    }

    @Override
    protected QueryMetricsArguments parse(String input) {
        QueryArgumentReader args = new QueryArgumentReader(input, getToolDefinition());
        return new QueryMetricsArguments(args.takeText("environmentId"), args.takeText("expectedBuildId"),
                args.takeList("metrics", String.class), args.takeText("mode"),
                args.takeList("groupBy", MetricGroup.class), args.takeList("filters", MetricFilter.class),
                args.takeText("startTime"), args.takeText("endTime"), args.takeLimit(),
                args.takeList("orderBy", MetricOrder.class), args.remainingFields());
    }

    @Override
    public QueryMetricsResponse execute(QueryMetricsArguments input, ToolContext context) {
        String platformToken = platformToken(account(context));
        JsonNode deployedAsset = deployedAsset(input.environmentId(), input.expectedBuildId(), platformToken, "METRIC", target -> true);
        String buildId = deployedAsset.path("buildId").asString();
        ObjectNode arguments = JSON_MAPPER.valueToTree(input);
        arguments.remove("environmentId");
        arguments.remove("expectedBuildId");
        if (!arguments.has("mode")) arguments.put("mode", "QUERY");
        if (!arguments.has("limit")) arguments.put("limit", DEFAULT_LIMIT);
        if (!Set.of("QUERY", "EXPLAIN").contains(arguments.path("mode").asString())) {
            throw error("指标查询模式须为 QUERY 或 EXPLAIN。");
        }
        JsonNode limit = arguments.path("limit");
        if (!limit.isMissingNode() && (!limit.isIntegralNumber() || !limit.canConvertToInt()
                || limit.intValue() < 1 || limit.intValue() > MAX_PREVIEW_LIMIT)) {
            throw error("limit 须为 1 到 " + MAX_PREVIEW_LIMIT + " 的整数。");
        }
        resolveDimensionPaths(arguments, buildId);
        ObjectNode result = submit(deployedAsset, "/queries", arguments, platformToken);
        String environmentId = deployedAsset.at("/target/environmentId").asString();
        QueryScope scope = new QueryScope(environmentId, deployedAsset.path("environmentName").asString(),
                buildId, result.path("businessTimezone"));
        return QueryResponseMapper.metrics(result, scope);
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
