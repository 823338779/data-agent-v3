package com.dataagent.tool;

import com.dataagent.model.time.CurrentTimeArguments;
import com.dataagent.model.time.CurrentTimeResponse;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.util.json.schema.JsonSchemaGenerator;
import org.springframework.stereotype.Component;

import java.time.DateTimeException;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;

/** 获取指定时区的当前时间。 */
@Component
public final class CurrentTimeTool extends AbstractTool<CurrentTimeArguments, CurrentTimeResponse> {
    /** 注册给 Agent 的工具名称。 */
    private static final String NAME = "current_time";
    /** 为模型说明工具用途和时区参数。 */
    private static final String DESCRIPTION = "获取指定 IANA 时区的当前日期和时间。zone 示例：Asia/Tokyo。";

    /** 提供给模型的名称、描述和 JSON 入参结构。 */
    private static final ToolDefinition DEFINITION = ToolDefinition.builder()
            .name(NAME).description(DESCRIPTION).inputSchema(JsonSchemaGenerator.generateForType(CurrentTimeArguments.class))
            .build();

    @Override
    public ToolDefinition getToolDefinition() {
        return DEFINITION;
    }

    @Override
    protected CurrentTimeArguments parse(String input) {
        return JSON_HELPER.fromJson(input, CurrentTimeArguments.class);
    }

    @Override
    public CurrentTimeResponse execute(CurrentTimeArguments query, ToolContext context) {
        // 按 IANA 时区读取当前时间，输出包含偏移和时区名。
        if (query.zone() == null || query.zone().isBlank()) {
            return new CurrentTimeResponse(null, "请提供 IANA 时区名称。");
        }
        try {
            String dateTime = ZonedDateTime.now(ZoneId.of(query.zone())).format(DateTimeFormatter.ISO_ZONED_DATE_TIME);
            return new CurrentTimeResponse(dateTime, null);
        } catch (DateTimeException ex) {
            return new CurrentTimeResponse(null, "无法识别时区，请使用 IANA 时区名称。");
        }
    }

    @Override
    protected String serialize(CurrentTimeResponse response) {
        return JSON_HELPER.toJson(response.error() != null ? response.error() : response.dateTime());
    }
}
