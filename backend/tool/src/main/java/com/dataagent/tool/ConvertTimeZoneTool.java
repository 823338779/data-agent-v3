package com.dataagent.tool;

import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.util.JsonHelper;
import org.springframework.ai.util.json.schema.JsonSchemaGenerator;
import org.springframework.stereotype.Component;

import java.time.DateTimeException;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/** 将带偏移的时间换算到目标时区。 */
@Component
public final class ConvertTimeZoneTool implements ToolCallback {
    private static final JsonHelper JSON_HELPER = new JsonHelper();

    /** 注册给 Agent 的工具名称。 */
    private static final String NAME = "convert_time_zone";
    /** 为模型说明源时间和目标时区的格式。 */
    private static final String DESCRIPTION = """
            把 dateTime 换算到 targetZone。dateTime 需包含 ISO 8601 时区偏移，例如 2026-12-02T23:30:00-05:00；
            targetZone 使用 IANA 时区名称，例如 Asia/Tokyo。
            """;

    /** dateTime 为带偏移的原时间，targetZone 为目标 IANA 时区名称。 */
    private record ConvertTimeZoneArguments(String dateTime, String targetZone) { }

    /** 提供给模型的名称、描述和 JSON 入参结构。 */
    private static final ToolDefinition DEFINITION = ToolDefinition.builder()
            .name(NAME).description(DESCRIPTION).inputSchema(JsonSchemaGenerator.generateForType(ConvertTimeZoneArguments.class))
            .build();

    @Override
    public ToolDefinition getToolDefinition() {
        return DEFINITION;
    }

    @Override
    public String call(String toolInput) {
        // 将模型传入的参数解码为业务输入，再把结果编码回工具响应。
        ConvertTimeZoneArguments query = JSON_HELPER.fromJson(toolInput, ConvertTimeZoneArguments.class);
        return JSON_HELPER.toJson(execute(query));
    }

    @Override
    public String call(String toolInput, ToolContext toolContext) {
        // 此工具只使用模型传入的参数。
        return call(toolInput);
    }

    private static String execute(ConvertTimeZoneArguments query) {
        // 保持同一时间点，按目标时区的夏令时与偏移规则计算当地时间。
        if (query.dateTime() == null || query.targetZone() == null) {
            return "请提供带偏移的日期时间和目标时区。";
        }
        try {
            return OffsetDateTime.parse(query.dateTime()).atZoneSameInstant(ZoneId.of(query.targetZone()))
                    .format(DateTimeFormatter.ISO_ZONED_DATE_TIME);
        } catch (DateTimeException ex) {
            return "日期时间或时区格式无效，请使用带偏移的 ISO 8601 时间和 IANA 时区名称。";
        }
    }
}
