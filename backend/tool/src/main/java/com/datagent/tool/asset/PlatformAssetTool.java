package com.datagent.tool.asset;

import com.datagent.model.Message;
import com.datagent.tool.AgentTool;
import com.datagent.tool.git.GitRepositoryFiles.BuildVersion;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** 发布平台只读能力，由运行时注入会话环境和同轮构建。 */
public final class PlatformAssetTool implements AgentTool {
    private static final String ENV = "environmentId", EXPECTED = "expectedBuildId", BUILD = "buildId", SCOPE = "scope";
    private static final String LIMIT = "limit", CURSOR = "cursor", NEXT = "nextCursor", KEYWORD = "keyword";
    private static final String ID = "resourceId", METRICS = "metrics", ASSET_TYPES = "assetTypes", ACCESS = "access";
    private static final String ENUM = "enum", MIN_ITEMS = "minItems", UNIQUE_ITEMS = "uniqueItems";
    private static final List<String> ASSET_FILTERS = List.of("METRIC", "DIMENSION", "DATASET");
    private static final List<String> ACCESS_FILTERS = List.of("ALL", "QUERYABLE");
    private static final String DIMENSION_INPUT = "传指标的 queryName";
    private static final String OFFSET = "offset", ROWS = "items", CODE = "code", CHANGED = "DEPLOYMENT_CHANGED";
    private static final TypeReference<LinkedHashMap<String, Object>> ARGUMENTS = new TypeReference<>() {};
    private static final String INVALID_SCOPE = "指标平台回执与本轮环境或构建不符";

    public enum Kind {
        ASSETS("search_assets", "找指标、维度和数据集", Map.of(ASSET_TYPES, ARRAY, KEYWORD, STRING,
                ACCESS, STRING, LIMIT, INTEGER, CURSOR, STRING), Set.of(), List.of(ROWS, NEXT)),
        METRIC_SEARCH("search_metrics", "按词找指标", Map.of(KEYWORD, STRING, LIMIT, INTEGER, CURSOR, STRING),
                Set.of(KEYWORD), List.of(ROWS, NEXT)),
        DEFINITION("get_metric_definition", "读指标定义", Map.of(ID, STRING), Set.of(ID),
                List.of(ID, "queryName", "label", "description", "queryNameUnique", "metricType", "definition", "unit")),
        DIMENSIONS("list_metric_dimensions", "查指标可用维度", Map.of(METRICS, ARRAY), Set.of(METRICS),
                List.of(METRICS, "dimensions")),
        SOURCE("read_resource_source", "读关联源码原文", Map.of(ID, STRING, OFFSET, INTEGER), Set.of(ID),
                List.of(ID, "source"));

        /** MCP 与模型共用的工具名。 */
        private final String name;
        /** 用于模型选工具的说明。 */
        private final String help;
        /** 模型可提供的参数与类型。 */
        private final Map<String, String> types;
        /** 模型必须提供的参数。 */
        private final Set<String> required;
        /** 允许进入模型的回执字段。 */
        private final List<String> fields;

        Kind(String name, String help, Map<String, String> types, Set<String> required, List<String> fields) {
            this.name = name;
            this.help = help;
            this.types = types;
            this.required = required;
            this.fields = fields;
        }

        private boolean search() { return this == ASSETS || this == METRIC_SEARCH; }
    }

    public record Scope(/** 已绑定的会话。 */ String sessionId, /** 会话环境。 */ UUID environmentId,
                        /** 同一轮读取共享的版本。 */ BuildVersion version) implements Context {}

    /** 平台只读工具调用端口。 */
    private final PlatformAssetClient client;
    /** 目录续页的本地游标。 */
    private final AssetSearchCursors cursors;
    /** 当前工具具体能力。 */
    private final Kind kind;

    public PlatformAssetTool(PlatformAssetClient client, AssetSearchCursors cursors, Kind kind) {
        this.client = client;
        this.cursors = cursors;
        this.kind = kind;
    }

    @Override public String name() { return kind.name; }
    @Override public String description() { return kind.help; }
    @Override public Map<String, String> parameters() { return kind.types; }
    @Override public String parameterType(String field) { return kind.types.get(field); }
    @Override public Set<String> requiredParameters() { return kind.required; }

    @Override public Map<String, Object> schema() {
        // 参数说明集中放在系统提示，保留模型上下文给定义和源码。
        Map<String, Object> fields = new LinkedHashMap<>();
        kind.types.forEach((key, type) -> fields.put(key, switch (key) {
            case ASSET_TYPES -> Map.of(TYPE, ARRAY, ITEMS, Map.of(TYPE, STRING, ENUM, ASSET_FILTERS),
                    MIN_ITEMS, 1, UNIQUE_ITEMS, true);
            case ACCESS -> Map.of(TYPE, STRING, ENUM, ACCESS_FILTERS);
            case METRICS -> Map.of(TYPE, ARRAY, ITEMS, Map.of(TYPE, STRING), MIN_ITEMS, 1, DESCRIPTION, DIMENSION_INPUT);
            default -> Map.of(TYPE, type);
        }));
        return kind.required.isEmpty() ? Map.of(TYPE, OBJECT, PROPERTIES, fields, ADDITIONAL, false)
                : Map.of(TYPE, OBJECT, PROPERTIES, fields, REQUIRED, kind.required, ADDITIONAL, false);
    }

    @Override public Supplier<Message> prepare(Call call, JsonNode args) {
        if (!(call.context() instanceof Scope scope) || scope.environmentId() == null) throw new SecurityException();
        return () -> read(call, args, scope);
    }

    private Message read(Call call, JsonNode args, Scope scope) {
        try {
            // 搜索首项可由平台定版，精确读取与续页先确认当前部署。
            Map<String, Object> params = call.json().convertValue(args, ARGUMENTS);
            String cursor = (String) params.remove(CURSOR);
            Map<String, Object> filters = new LinkedHashMap<>(params);
            filters.remove(LIMIT);
            UUID expected = scope.version().buildId();
            if (expected == null && (!kind.search() || cursor != null)) expected = client.activeBuild(scope.environmentId());
            if (cursor != null) params.put(CURSOR, cursors.resolve(scope, expected, name(), filters, cursor));
            params.put(ENV, scope.environmentId().toString());
            if (expected != null) params.put(EXPECTED, expected.toString());
            JsonNode upstream = client.call(name(), params);

            // 核对固定作用域后只投影业务字段，游标使用本地引用。
            JsonNode returned = upstream.path(SCOPE);
            UUID deployment = uuid(returned.path(BUILD));
            if (!scope.environmentId().equals(uuid(returned.path(ENV)))
                    || expected != null && !expected.equals(deployment)) throw new IllegalStateException(INVALID_SCOPE);
            ObjectNode result = call.json().createObjectNode();
            for (String field : kind.fields) {
                if (!upstream.has(field)) throw new IllegalStateException(INVALID_SCOPE);
                result.set(field, upstream.get(field));
            }
            if (kind.search() && !result.path(NEXT).isNull()) {
                String remote = result.path(NEXT).stringValue(null);
                if (remote == null || remote.isBlank()) throw new IllegalStateException(INVALID_SCOPE);
                result.put(NEXT, cursors.save(scope, deployment, name(), filters, remote));
            }
            scope.version().verify(deployment);
            return Message.result(call.request(), call.json().writeValueAsString(result), true);
        } catch (InputError invalid) {
            return call.failed(invalid.getMessage());
        } catch (PlatformAssetClient.Failure failure) {
            if (CHANGED.equals(failure.code())) throw failure;
            return call.failed(Map.of(CODE, failure.code(), ERROR, failure.getMessage()));
        }
    }

    private static UUID uuid(JsonNode node) {
        String value = node.stringValue("");
        try {
            UUID id = UUID.fromString(value);
            if (id.toString().equalsIgnoreCase(value)) return id;
        } catch (IllegalArgumentException invalid) {
            // 畸形的上游作用域不能进入工具回执。
        }
        throw new IllegalStateException(INVALID_SCOPE);
    }
}
