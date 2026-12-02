package com.datagent.tool.asset;

import static com.datagent.tool.ToolInvocation.ERROR;
import static com.datagent.tool.ToolInvocation.SUMMARY;

import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import com.datagent.tool.ToolInputException;
import com.datagent.tool.ToolInvocation;
import com.datagent.tool.git.GitRepositoryFiles.BuildVersion;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Schema;
import java.math.BigInteger;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.ai.tool.function.FunctionToolCallback;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/** 发布平台只读能力，由运行时注入会话环境和同轮构建。 */
public final class PlatformAssetTool {
    private static final String ENV = "environmentId", EXPECTED = "expectedBuildId", BUILD = "buildId", SCOPE = "scope";
    private static final String LIMIT = "limit", CURSOR = "cursor", NEXT = "nextCursor";
    private static final String ID = "resourceId", METRICS = "metrics", ACCESS = "access";
    private static final String METRIC = "METRIC", DIMENSION = "DIMENSION", DATASET = "DATASET";
    private static final String ALL = "ALL", QUERYABLE = "QUERYABLE", SCOPE_NOTE = "scopeNote";
    private static final String CATALOG_NOTE = "环境目录包含未授权资产，granted=false 的条目不属于账号可查清单。";
    private static final String EMPTY_ACCOUNT_PAGE = "当前账号在这些筛选条件下有 0 项可查资产。";
    /** 只匹配完整、明确询问本人可用清单的短问句，复合问题继续使用模型选择的范围。 */
    private static final Pattern PERSONAL_LIST = Pattern.compile(
            "请?(?:帮我)?(?:查(?:询)?(?:一下)?)?(?:现在|当前)?我(?:有|能查|可查|可以查询|有权限查询)哪些(?:指标|维度|数据集)[呢吗？?。！!]*");
    private static final String DIMENSION_INPUT = "传指标的 queryName";
    private static final String CURSOR_INPUT = "首页省略。续页原样传同一工具、相同筛选条件上一页返回的 nextCursor。返回 null 时结束。";
    private static final String ACCESS_INPUT = "“我有哪些指标、维度或数据集”选 QUERYABLE；仅在浏览整个环境目录时选 ALL。";
    private static final String HAS_MORE = "hasMore", PAGINATION = "pagination", LAST_PAGE = "已到末页，请汇总本次搜索结果。";
    private static final String ROWS = "items", CODE = "code", CHANGED = "DEPLOYMENT_CHANGED";
    private static final TypeReference<LinkedHashMap<String, Object>> ARGUMENTS = new TypeReference<>() {};
    private static final String INVALID_SCOPE = "指标平台回执与本轮环境或构建不符";

    // 这些入参同时决定原生回调的反序列化类型和模型可见的 JSON Schema。
    private record AssetSearch(
            /** 限定资产类别，顺序与请求一致。 */
            @ToolParam(required = false) @ArraySchema(minItems = 1, uniqueItems = true,
                    schema = @Schema(allowableValues = {METRIC, DIMENSION, DATASET})) List<String> assetTypes,
            /** 目录检索词。 */ @ToolParam(required = false) String keyword,
            /** 当前账号的可见范围。 */ @ToolParam(required = false, description = ACCESS_INPUT)
            @Schema(allowableValues = {ALL, QUERYABLE}) String access,
            /** 单页条数。 */ @ToolParam(required = false) BigInteger limit,
            /** 当前会话中上一页的本地游标。 */ @ToolParam(required = false, description = CURSOR_INPUT) String cursor) {}

    private record MetricSearch(/** 指标检索词。 */ String keyword,
            /** 单页条数。 */ @ToolParam(required = false) BigInteger limit,
            /** 当前会话中上一页的本地游标。 */ @ToolParam(required = false, description = CURSOR_INPUT) String cursor) {}

    private record Definition(/** 指标的资源标识。 */ String resourceId) {}
    private record Dimensions(/** 指标的查询名。 */ @ArraySchema(minItems = 1,
            arraySchema = @Schema(description = DIMENSION_INPUT)) List<String> metrics) {}
    private record Source(/** 资源标识。 */ String resourceId,
                          /** 源码读取的起点。 */ @ToolParam(required = false) BigInteger offset) {}

    public enum Kind {
        ASSETS("search_assets", "列出环境资产。查询当前账号可用资产时选 QUERYABLE，浏览全部目录时选 ALL。", AssetSearch.class, List.of(NEXT, ROWS)),
        METRIC_SEARCH("search_metrics", "按具体关键词查找指标定义。列举指标请用 search_assets。", MetricSearch.class, List.of(NEXT, ROWS)),
        DEFINITION("get_metric_definition", "读指标定义", Definition.class,
                List.of(ID, "queryName", "label", "description", "queryNameUnique", "metricType", "definition", "unit")),
        DIMENSIONS("list_metric_dimensions", "查指标可用维度", Dimensions.class, List.of(METRICS, "dimensions")),
        SOURCE("read_resource_source", "读关联源码原文", Source.class, List.of(ID, "source"));

        /** MCP 与模型共用的工具名。 */
        private final String name;
        /** 用于模型选工具的说明。 */
        private final String help;
        /** 回调接收的平台操作入参类型。 */
        private final Class<? extends Record> inputType;
        /** 允许进入模型的回执字段。 */
        private final List<String> fields;

        Kind(String name, String help, Class<? extends Record> inputType, List<String> fields) {
            this.name = name;
            this.help = help;
            this.inputType = inputType;
            this.fields = fields;
        }

        private static boolean search(String name) {
            return ASSETS.name.equals(name) || METRIC_SEARCH.name.equals(name);
        }
    }

    public record Scope(/** 已绑定的会话。 */ String sessionId, /** 会话环境。 */ UUID environmentId,
                        /** 同一轮读取共享的版本。 */ BuildVersion version) {}

    /** 平台只读工具调用端口。 */
    private final PlatformAssetClient client;
    /** 目录续页的本地游标。 */
    private final AssetSearchCursors cursors;
    /** 当前工具具体能力。 */
    private final Kind kind;
    /** 由 Spring AI 负责绑定入参、执行查询和编码回执的回调。 */
    private final ToolCallback callback;

    public PlatformAssetTool(PlatformAssetClient client, AssetSearchCursors cursors, Kind kind) {
        this.client = client;
        this.cursors = cursors;
        this.kind = kind;
        this.callback = FunctionToolCallback.builder(kind.name, this::read)
                .description(kind.help).toolCallResultConverter(new ToolInvocation.ReceiptConverter())
                .inputType(kind.inputType).build();
    }

    public String name() { return kind.name; }
    public ToolCallback callback() { return callback; }

    /** 只有平台操作需要绑定当前会话的环境与部署版本。 */
    public static boolean isPlatform(String name) {
        for (Kind operation : Kind.values()) {
            if (operation.name.equals(name)) return true;
        }
        return false;
    }

    /** 旧轮次保留资产和分页事实，省去只对原查询有意义的续页凭据。 */
    public static String forHistory(String toolName, String text, boolean arguments, ObjectMapper json) {
        if (!Kind.search(toolName)) return text;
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

    private ToolResultPart read(Record args, ToolContext context) {
        // 只允许读取运行时绑定环境中的资产，用户不能通过模型参数指定环境或构建。
        ToolInvocation call = ToolInvocation.from(context);
        if (!(call.scope() instanceof Scope scope) || scope.environmentId() == null) throw new SecurityException();
        call.started();
        try {
            // 搜索首项可由平台定版，精确读取与续页先确认当前部署。
            Map<String, Object> params = call.json().convertValue(args, ARGUMENTS);
            params.values().removeIf(Objects::isNull);
            // 对明确的个人清单按当前用户请求选择查询范围，再绑定分页条件。
            if (kind == Kind.ASSETS && asksForPersonalList(call.messages())) params.put(ACCESS, QUERYABLE);
            String cursor = (String) params.remove(CURSOR);
            // 模型有时会给可选字符串填空值，此时仍按首页请求，由平台确定构建。
            if (cursor != null && cursor.isBlank()) cursor = null;
            Map<String, Object> filters = new LinkedHashMap<>(params);
            filters.remove(LIMIT);
            UUID expected = scope.version().buildId();
            boolean search = Kind.search(name());
            if (expected == null && (!search || cursor != null)) expected = client.activeBuild(scope.environmentId());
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
            if (search && upstream.path(NEXT).isNull()) result.put(PAGINATION, LAST_PAGE);
            for (String field : kind.fields) {
                if (!upstream.has(field)) throw new IllegalStateException(INVALID_SCOPE);
                result.set(field, upstream.get(field));
            }
            if (search && !result.path(NEXT).isNull()) {
                String remote = result.path(NEXT).stringValue(null);
                if (remote == null || remote.isBlank()) throw new IllegalStateException(INVALID_SCOPE);
                result.put(NEXT, cursors.save(scope, deployment, name(), filters, remote));
            }
            scope.version().verify(deployment);
            return call.success(result);
        } catch (ToolInputException invalid) {
            return call.failed(invalid.getMessage());
        } catch (PlatformAssetClient.Failure failure) {
            if (CHANGED.equals(failure.code())) throw failure;
            return call.failed(Map.of(CODE, failure.code(), ERROR, failure.getMessage()));
        }
    }

    private static boolean asksForPersonalList(List<Message> messages) {
        // 从最新的本轮用户输入取意图，历史问句和工具回执不参与选范围。
        for (Message message : messages.reversed()) {
            if (!(message instanceof UserMessage)) continue;
            return PERSONAL_LIST.matcher(message.getText().strip()).matches();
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
