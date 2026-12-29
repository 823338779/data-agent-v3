package com.dataagent.tool.ods;

import com.dataagent.model.account.AccountException;
import com.dataagent.model.account.AccountToolContext;
import com.dataagent.model.ods.OdsBinding;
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
import lombok.RequiredArgsConstructor;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

@Component
@RequiredArgsConstructor
public final class OdsQueryTool extends AbstractTool<OdsQueryArguments, Object> {
    public static final String NAME = "ods_query";
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build();
    private static final ToolDefinition DEFINITION = ToolDefinition.builder()
            .name(NAME)
            .description("在用户选择的数据库中直接执行 SQL，按顺序返回结果集或影响行数。"
                    + "探查数据时优先聚合或写 LIMIT。写入会直接生效，失败后先核实已执行的变更。")
            .inputSchema(ToolSchemaGenerator.generateForType(OdsQueryArguments.class))
            .build();
    private final OdsSourceResolver sources;
    private final OdsQueryRunner runner;

    @Override public ToolDefinition getToolDefinition() {
        return DEFINITION;
    }

    @Override protected Object executeInput(String input, ToolContext context) {
        try {
            return super.executeInput(input, context);
        } catch (JacksonException failure) {
            return error(context, "ODS_INVALID_ARGUMENT", "只需传入 sql 字符串，分页请写在 SQL 中");
        } catch (OdsException failure) {
            return error(context, failure.code(), failure.getMessage());
        } catch (AccountException failure) {
            return error(context, failure.code(), failure.getMessage());
        }
    }

    @Override protected OdsQueryArguments parse(String input) {
        OdsQueryArguments args = JSON.readValue(input, OdsQueryArguments.class);
        if (args == null || args.sql() == null || args.sql().isBlank()) {
            throw new OdsException("ODS_INVALID_ARGUMENT", "请提供要执行的 SQL");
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
        try (Connection db = sources.open(account.userId(), selection)) {
            Object data = runner.execute(db, input.sql());
            return Map.of("readAt", Instant.now().toString(), "data", data);
        } catch (SQLException failure) {
            throw OdsException.database(failure);
        } finally {
            if (!sources.current(account.userId(), selection)) throw invalidSource();
        }
    }

    private Object error(ToolContext context, String code, String message) {
        Map<String, String> body = Map.of("code", code, "message", message);
        if (context == null || !context.getContext().containsKey(TOOL_CALL_ID)) return body;
        return new ToolReceiptResult(new ToolResultPart(toolCallId(context), NAME,
                List.of(TextPart.of(serialize(body))), true, null, Map.of("odsError", code)));
    }

    private OdsException invalidSource() {
        return new OdsException("ODS_SOURCE_INVALID", "上游数据源已变更或删除，请在新会话中选择数据源");
    }
}
