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
import java.util.regex.Pattern;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/** 发布平台只读能力，由运行时注入会话环境和同轮构建。 */
public final class PlatformAssetTool implements AgentTool {
    private static final String ENV = "environmentId", EXPECTED = "expectedBuildId", BUILD = "buildId", SCOPE = "scope";
    private static final String LIMIT = "limit", CURSOR = "cursor", NEXT = "nextCursor", KEYWORD = "keyword";
    private static final String ID = "resourceId", METRICS = "metrics", ASSET_TYPES = "assetTypes", ACCESS = "access";
    private static final String ENUM = "enum", MIN_ITEMS = "minItems", UNIQUE_ITEMS = "uniqueItems";
    private static final List<String> ASSET_FILTERS = List.of("METRIC", "DIMENSION", "DATASET");
    private static final String ALL = "ALL", QUERYABLE = "QUERYABLE", SCOPE_NOTE = "scopeNote";
    private static final List<String> ACCESS_FILTERS = List.of(ALL, QUERYABLE);
    private static final String CATALOG_NOTE = "环境目录包含未授权资产，granted=false 的条目不属于账号可查清单。";
    private static final String EMPTY_ACCOUNT_PAGE = "当前账号在这些筛选条件下有 0 项可查资产。";
    private static final String TASK = "[本轮任务] ", SUPPLEMENT = "[本轮补充] ";
    /** 只匹配完整、明确询问本人可用清单的短问句，复合问题继续使用模型选择的范围。 */
    private static final Pattern PERSONAL_LIST = Pattern.compile(
            "请?(?:帮我)?(?:查(?:询)?(?:一下)?)?(?:现在|当前)?我(?:有|能查|可查|可以查询|有权限查询)哪些(?:指标|维度|数据集)[呢吗？?。！!]*");
    private static final String DIMENSION_INPUT = "传指标的 queryName";
    private static final String CURSOR_INPUT = "首页省略。续页原样传同一工具、相同筛选条件上一页返回的 nextCursor。返回 null 时结束。";
    private static final String ACCESS_INPUT = "“我有哪些指标、维度或数据集”选 QUERYABLE；仅在浏览整个环境目录时选 ALL。";
    private static final String HAS_MORE = "hasMore", PAGINATION = "pagination", LAST_PAGE = "已到末页，请汇总本次搜索结果。";
    private static final String OFFSET = "offset", ROWS = "items", CODE = "code", CHANGED = "DEPLOYMENT_CHANGED";
    private static final TypeReference<LinkedHashMap<String, Object>> ARGUMENTS = new TypeReference<>() {};
    private static final String INVALID_SCOPE = "指标平台回执与本轮环境或构建不符";

    public enum Kind {
        ASSETS("search_assets", "列出环境资产。查询当前账号可用资产时选 QUERYABLE，浏览全部目录时选 ALL。", Map.of(ASSET_TYPES, ARRAY, KEYWORD, STRING,
                ACCESS, STRING, LIMIT, INTEGER, CURSOR, STRING), Set.of(), List.of(NEXT, ROWS)),
        METRIC_SEARCH("search_metrics", "按具体关键词查找指标定义。列举指标请用 search_assets。", Map.of(KEYWORD, STRING, LIMIT, INTEGER, CURSOR, STRING),
                Set.of(KEYWORD), List.of(NEXT, ROWS)),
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

    @Override public boolean available(boolean modeling) { return !modeling; }
    @Override public String name() { return kind.name; }
    @Override public String description() { return kind.help; }
    @Override public Map<String, String> parameters() { return kind.types; }
    @Override public String parameterType(String field) { return kind.types.get(field); }
    @Override public Set<String> requiredParameters() { return kind.required; }

    /** 旧轮次保留资产和分页事实，省去只对原查询有意义的续页凭据。 */
    public String forHistory(String text, boolean arguments, ObjectMapper json) {
        if (!kind.search()) return text;
        String field = arguments ? CURSOR : NEXT;
        try {
            if (json.readTree(text) instanceof ObjectNode object && object.has(field)) {
                JsonNode cursor = object.remove(field);
                if (!arguments) object.put(HAS_MORE, !cursor.isNull());
                return json.writeValueAsString(object);
            }
        } catch (JacksonException malformed) {
            // 参数校验失败的历史调用可能不是 JSON，仍保留其原始诊断。
        }
        return text;
    }

    @Override public Map<String, Object> schema() {
        // 在入参旁说明分页和标识符的来源，模型可直接依据 schema 组装调用。
        Map<String, Object> fields = new LinkedHashMap<>();
        kind.types.forEach((key, type) -> fields.put(key, switch (key) {
            case ASSET_TYPES -> Map.of(TYPE, ARRAY, ITEMS, Map.of(TYPE, STRING, ENUM, ASSET_FILTERS),
                    MIN_ITEMS, 1, UNIQUE_ITEMS, true);
            case ACCESS -> Map.of(TYPE, STRING, ENUM, ACCESS_FILTERS, DESCRIPTION, ACCESS_INPUT);
            case CURSOR -> Map.of(TYPE, STRING, DESCRIPTION, CURSOR_INPUT);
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
            // 对明确的个人清单按当前用户请求选择查询范围，再绑定分页条件。
            if (kind == Kind.ASSETS && asksForPersonalList(call.messages())) params.put(ACCESS, QUERYABLE);
            String cursor = (String) params.remove(CURSOR);
            // 模型有时会给可选字符串填空值，此时仍按首页请求，由平台确定构建。
            if (cursor != null && cursor.isBlank()) cursor = null;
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
            // 即使模型选错查询范围，也能从回执识别目录并改查当前账号可用清单。
            if (kind == Kind.ASSETS) {
                String access = (String) params.getOrDefault(ACCESS, ALL);
                result.put(ACCESS, access);
                if (ALL.equals(access)) result.put(SCOPE_NOTE, CATALOG_NOTE);
                if (QUERYABLE.equals(access) && cursor == null && upstream.path(NEXT).isNull()
                        && upstream.path(ROWS).isArray() && upstream.path(ROWS).isEmpty()) result.put(SUMMARY, EMPTY_ACCOUNT_PAGE);
            }
            // 将末页提示置于长列表前面，截短的模型预览也能看见分页已结束。
            if (kind.search() && upstream.path(NEXT).isNull()) result.put(PAGINATION, LAST_PAGE);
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

    private static boolean asksForPersonalList(List<Message> messages) {
        // 从最新的本轮用户输入取意图，历史问句和工具回执不参与选范围。
        for (Message message : messages.reversed()) {
            if (!Message.USER.equals(message.role())) continue;
            String text = message.content();
            if (text.startsWith(TASK)) return PERSONAL_LIST.matcher(text.substring(TASK.length()).strip()).matches();
            if (text.startsWith(SUPPLEMENT)) return PERSONAL_LIST.matcher(text.substring(SUPPLEMENT.length()).strip()).matches();
        }
        return false;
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
