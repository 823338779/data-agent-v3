package com.dataagent.tool;

import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.util.JsonHelper;
import org.springframework.ai.util.json.schema.JsonSchemaGenerator;
import org.springframework.stereotype.Component;

import java.time.DateTimeException;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;

/** 获取指定时区的当前时间。 */
@Component
public final class CurrentTimeTool implements ToolCallback {
    private static final JsonHelper JSON_HELPER = new JsonHelper();

    /** 注册给 Agent 的工具名称。 */
    private static final String NAME = "current_time";
    /** 为模型说明工具用途和时区参数。 */
    private static final String DESCRIPTION = "获取指定 IANA 时区的当前日期和时间。zone 示例：Asia/Tokyo。";

    /** zone 为要查询当前时间的 IANA 时区名称。 */
    private record CurrentTimeArguments(String zone) { }

    /** 提供给模型的名称、描述和 JSON 入参结构。 */
    private static final ToolDefinition DEFINITION = ToolDefinition.builder()
            .name(NAME).description(DESCRIPTION).inputSchema(JsonSchemaGenerator.generateForType(CurrentTimeArguments.class))
            .build();

    @Override
    public ToolDefinition getToolDefinition() {
        return DEFINITION;
    }

    @Override
    public String call(String toolInput) {
        // 将模型传入的参数解码为业务输入，再把结果编码回工具响应。
        CurrentTimeArguments query = JSON_HELPER.fromJson(toolInput, CurrentTimeArguments.class);
        return JSON_HELPER.toJson(execute(query));
    }

    @Override
    public String call(String toolInput, ToolContext toolContext) {
        // 此工具只使用模型传入的参数。
        return call(toolInput);
    }

    private static String execute(CurrentTimeArguments query) {
        // 按 IANA 时区读取当前时间，输出包含偏移和时区名。
        if (query.zone() == null || query.zone().isBlank()) {
            return "请提供 IANA 时区名称。";
        }
        try {
            return ZonedDateTime.now(ZoneId.of(query.zone())).format(DateTimeFormatter.ISO_ZONED_DATE_TIME);
        } catch (DateTimeException ex) {
            return "无法识别时区，请使用 IANA 时区名称。";
        }
    }
}
