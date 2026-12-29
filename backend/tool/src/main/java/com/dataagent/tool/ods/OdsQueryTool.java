package com.dataagent.tool.ods;

import com.dataagent.model.account.AccountException;
import com.dataagent.model.account.AccountToolContext;
import com.dataagent.model.ods.OdsBinding;
import com.dataagent.model.ods.OdsConnection;
import com.dataagent.model.ods.OdsParsedQuery;
import com.dataagent.model.ods.OdsQueryArguments;
import com.dataagent.model.ods.OdsSelection;
import com.dataagent.model.tool.ToolReceiptResult;
import com.dataagent.tool.AbstractTool;
import com.dataagent.tool.ToolSchemaGenerator;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.json.JsonMapper;

@Component
public final class OdsQueryTool extends AbstractTool<OdsQueryArguments, Object> {
    public static final String NAME = "ods_query";
    private static final int DEFAULT_LIMIT = 100;
    private static final int MAX_LIMIT = 500;
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS).build();
    private final OdsSourceResolver sources;
    private final StarRocksConnections connections;
    private final OdsReceiptWriter writer;
    private final StarRocksCatalog catalog;
    private final OdsSqlPolicy policy;
    private final OdsQueryRunner runner;
    private final ToolDefinition definition;

    public OdsQueryTool(OdsSourceResolver sources, StarRocksConnections connections, OdsReceiptWriter writer,
            StarRocksCatalog catalog, OdsSqlPolicy policy, OdsQueryRunner runner) {
        this.sources = sources;
        this.connections = connections;
        this.writer = writer;
        this.catalog = catalog;
        this.policy = policy;
        this.runner = runner;
        this.definition = ToolDefinition.builder()
                .name(NAME)
                .description("在本会话所选的上游数据源中查询原始业务表。仅限指定 StarRocks schema 的单条只读查询。"
                        + "用 SHOW TABLES [LIKE '模式'] 列出原生表，用 DESC 表名 查看结构与键，用 SELECT 核实字段、粒度或关联（优先聚合）。"
                        + "收到 SQL 修正提示时，按提示修改后重新调用本工具，不要原样重试。认证、权限或数据源失效时停止重试。")
                .inputSchema(ToolSchemaGenerator.generateForType(OdsQueryArguments.class))
                .build();
    }

    @Override public ToolDefinition getToolDefinition() {
        return definition;
    }

    @Override protected Object executeInput(String input, ToolContext context) {
        try {
            return execute(parse(input), context);
        } catch (JacksonException failure) {
            return error(context, "ODS_INVALID_ARGUMENT", "请按工具定义填写参数，不允许额外字段或连接信息");
        } catch (OdsException failure) {
            return error(context, failure.code(), failure.getMessage());
        } catch (AccountException failure) {
            return error(context, failure.code(), failure.getMessage());
        }
    }

    @Override protected OdsQueryArguments parse(String input) {
        OdsQueryArguments args = JSON.readValue(input, OdsQueryArguments.class);
        if (args == null || args.sql() == null || args.sql().isBlank()
                || args.limit() != null && (args.limit() < 1 || args.limit() > MAX_LIMIT)
                || args.offset() != null && (args.offset() < 0 || args.offset() > Integer.MAX_VALUE - MAX_LIMIT)) {
            throw new OdsException("ODS_INVALID_ARGUMENT", "请按工具定义核对必填参数、分页及行数范围");
        }
        return args;
    }

    @Override public Object execute(OdsQueryArguments input, ToolContext context) {
        if (context == null || !(context.getContext().get(OdsBinding.CONTEXT_KEY) instanceof OdsBinding binding)) {
            throw new OdsException("ODS_SOURCE_REQUIRED", "请先在输入框选择上游数据源，然后发送「继续」");
        }
        if (binding.invalid() || !(context.getContext().get(AccountToolContext.TOOL_CONTEXT_KEY)
                instanceof AccountToolContext account)) {
            throw invalidSource();
        }
        OdsSelection selection = new OdsSelection(binding.dataSourceId(), binding.scopeVersion());
        OdsConnection settings = sources.resolve(account.userId(), selection);
        String receipt;
        try {
            receipt = readReceipt(input, binding, settings);
        } catch (OdsException failure) {
            requireCurrent(account, selection);
            throw failure;
        }
        requireCurrent(account, selection);
        return receipt;
    }

    private String readReceipt(OdsQueryArguments input, OdsBinding binding, OdsConnection settings) {
        int limit = input.limit() == null ? DEFAULT_LIMIT : input.limit();
        int offset = input.offset() == null ? 0 : input.offset();
        Object data;
        try (Connection db = connections.open(settings)) {
            OdsParsedQuery parsed = policy.parse(settings.schema(), input.sql(), limit, input.offset(),
                    name -> catalog.requireTable(db, settings.schema(), name));
            data = switch (parsed.operation()) {
                case SHOW_TABLES -> catalog.list(db, settings.schema(), parsed.likePattern(), offset, limit);
                case DESCRIBE_TABLE -> catalog.describe(db, settings.schema(), parsed.table(), offset, limit);
                case SELECT -> runner.read(db, parsed.preparedSql(), limit);
            };
        } catch (SQLException failure) {
            throw OdsException.database(failure);
        }
        return writer.success(binding, Instant.now(), data);
    }

    private Object error(ToolContext context, String code, String message) {
        String body = writer.error(code, message);
        if (context == null || !context.getContext().containsKey(TOOL_CALL_ID)) return body;
        return new ToolReceiptResult(new ToolResultPart(toolCallId(context), definition.name(),
                List.of(TextPart.of(body)), true, null, Map.of("odsError", code)));
    }

    private void requireCurrent(AccountToolContext account, OdsSelection selection) {
        if (!sources.current(account.userId(), selection)) throw invalidSource();
    }

    private OdsException invalidSource() {
        return new OdsException("ODS_SOURCE_INVALID", "上游数据源已变更或删除，请在新会话中选择数据源");
    }

    @Override protected String serialize(Object value) {
        return (String) value;
    }
}
