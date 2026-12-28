package com.dataagent.tool.ods;

import com.dataagent.model.account.AccountException;
import com.dataagent.model.account.AccountToolContext;
import com.dataagent.model.ods.*;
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
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.json.JsonMapper;

public abstract class OdsTool<I> extends AbstractTool<I, Object> {
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS).build();
    private final OdsSourceResolver sources;
    private final StarRocksConnections connections;
    private final OdsReceiptWriter writer;
    protected final StarRocksCatalog catalog;
    private final ToolDefinition definition;

    protected OdsTool(OdsSourceResolver sources, StarRocksConnections connections, OdsReceiptWriter writer,
            StarRocksCatalog catalog, String name, String description, Class<I> type) {
        this.sources = sources;
        this.connections = connections;
        this.writer = writer;
        this.catalog = catalog;
        this.definition = ToolDefinition.builder().name(name).description(description)
                .inputSchema(ToolSchemaGenerator.generateForType(type)).build();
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

    private Object error(ToolContext context, String code, String message) {
        String body = writer.error(code, message);
        if (context == null || !context.getContext().containsKey(TOOL_CALL_ID)) return body;
        return new ToolReceiptResult(new ToolResultPart(toolCallId(context), definition.name(),
                List.of(TextPart.of(body)), true, null, Map.of("odsError", code)));
    }

    @Override public Object execute(I input, ToolContext context) {
        if (context == null || !(context.getContext().get(OdsBinding.CONTEXT_KEY) instanceof OdsBinding binding)) {
            throw new OdsException("ODS_SOURCE_REQUIRED", "请先在输入框选择 ODS 数据源，然后发送「继续」");
        }
        if (binding.invalid() || !(context.getContext().get(AccountToolContext.TOOL_CONTEXT_KEY)
                instanceof AccountToolContext account)) throw invalidSource();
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

    private void requireCurrent(AccountToolContext account, OdsSelection selection) {
        if (!sources.current(account.userId(), selection)) throw invalidSource();
    }

    private String readReceipt(I input, OdsBinding binding, OdsConnection settings) {
        Object data;
        try (Connection db = connections.open(settings)) {
            data = read(input, db, settings.schema());
        } catch (SQLException failure) {
            throw OdsException.database(failure);
        }
        return writer.success(binding, Instant.now(), data);
    }

    private OdsException invalidSource() {
        return new OdsException("ODS_SOURCE_INVALID", "原数据源已变更或删除，请选择数据源新建会话");
    }

    protected I arguments(String input, Class<I> type) {
        I args = JSON.readValue(input, type);
        if (args == null) throw invalidArguments();
        return args;
    }

    protected void checkPage(Integer offset, Integer limit) {
        if (offset != null && (offset < 0 || offset > Integer.MAX_VALUE - 100)
                || limit != null && (limit < 1 || limit > 100)) throw invalidArguments();
    }

    protected OdsException invalidArguments() {
        return new OdsException("ODS_INVALID_ARGUMENT", "请按工具定义核对必填参数、分页及行数范围");
    }

    @Override protected String serialize(Object value) {
        return (String) value;
    }

    protected abstract Object read(I args, Connection db, String schema);
}
