package com.dataagent.tool;

import com.dataagent.model.time.ConvertTimeZoneArguments;
import com.dataagent.model.time.ConvertTimeZoneResponse;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.util.json.schema.JsonSchemaGenerator;
import org.springframework.stereotype.Component;

import java.time.DateTimeException;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/** 将带偏移的时间换算到目标时区。 */
@Component
public final class ConvertTimeZoneTool extends AbstractTool<ConvertTimeZoneArguments, ConvertTimeZoneResponse> {
    /** 注册给 Agent 的工具名称。 */
    private static final String NAME = "convert_time_zone";
    /** 为模型说明源时间和目标时区的格式。 */
    private static final String DESCRIPTION = """
            把 dateTime 换算到 targetZone。dateTime 需包含 ISO 8601 时区偏移，例如 2026-12-02T23:30:00-05:00；
            targetZone 使用 IANA 时区名称，例如 Asia/Tokyo。
            """;

    /** 提供给模型的名称、描述和 JSON 入参结构。 */
    private static final ToolDefinition DEFINITION = ToolDefinition.builder()
            .name(NAME).description(DESCRIPTION).inputSchema(JsonSchemaGenerator.generateForType(ConvertTimeZoneArguments.class))
            .build();

    @Override
    public ToolDefinition getToolDefinition() {
        return DEFINITION;
    }

    @Override
    protected ConvertTimeZoneArguments parse(String input) {
        return JSON_HELPER.fromJson(input, ConvertTimeZoneArguments.class);
    }

    @Override
    public ConvertTimeZoneResponse execute(ConvertTimeZoneArguments query, ToolContext context) {
        // 保持同一时间点，按目标时区的夏令时与偏移规则计算当地时间。
        if (query.dateTime() == null || query.targetZone() == null) {
            return new ConvertTimeZoneResponse(null, "请提供带偏移的日期时间和目标时区。");
        }
        try {
            String dateTime = OffsetDateTime.parse(query.dateTime()).atZoneSameInstant(ZoneId.of(query.targetZone()))
                    .format(DateTimeFormatter.ISO_ZONED_DATE_TIME);
            return new ConvertTimeZoneResponse(dateTime, null);
        } catch (DateTimeException ex) {
            return new ConvertTimeZoneResponse(null, "日期时间或时区格式无效，请使用带偏移的 ISO 8601 时间和 IANA 时区名称。");
        }
    }

    @Override
    protected String serialize(ConvertTimeZoneResponse response) {
        return JSON_HELPER.toJson(response.error() != null ? response.error() : response.dateTime());
    }
}
