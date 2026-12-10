package com.dataagent.tool;

import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.util.JsonHelper;
import org.springframework.ai.util.json.schema.JsonSchemaGenerator;
import org.springframework.stereotype.Component;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;

/** 按日历计算两个日期相隔的天数。 */
@Component
public final class DaysBetweenTool implements ToolCallback {
    private static final JsonHelper JSON_HELPER = new JsonHelper();

    /** 注册给 Agent 的工具名称。 */
    private static final String NAME = "days_between";
    /** 为模型说明日期参数格式和负数结果。 */
    private static final String DESCRIPTION = """
            计算从 startDate 到 endDate 相隔的天数，输入使用 ISO 日期，例如 2024-02-29。
            同一天返回 0，结束日期早于开始日期时返回负数。
            """;

    /** startDate 与 endDate 是用于计算日期差的起止日期。 */
    private record DaysBetweenArguments(String startDate, String endDate) { }

    /** 提供给模型的名称、描述和 JSON 入参结构。 */
    private static final ToolDefinition DEFINITION = ToolDefinition.builder()
            .name(NAME).description(DESCRIPTION).inputSchema(JsonSchemaGenerator.generateForType(DaysBetweenArguments.class))
            .build();

    @Override
    public ToolDefinition getToolDefinition() {
        return DEFINITION;
    }

    @Override
    public String call(String toolInput) {
        // 将模型传入的参数解码为业务输入，再把结果编码回工具响应。
        DaysBetweenArguments range = JSON_HELPER.fromJson(toolInput, DaysBetweenArguments.class);
        return JSON_HELPER.toJson(execute(range));
    }

    @Override
    public String call(String toolInput, ToolContext toolContext) {
        // 此工具只使用模型传入的参数。
        return call(toolInput);
    }

    private static String execute(DaysBetweenArguments range) {
        // 按日历日期计算有符号天数，覆盖闰日且避免时区对结果产生影响。
        if (range.startDate() == null || range.endDate() == null) {
            return "请提供开始日期和结束日期。";
        }
        try {
            long days = ChronoUnit.DAYS.between(LocalDate.parse(range.startDate()), LocalDate.parse(range.endDate()));
            return Long.toString(days);
        } catch (DateTimeException ex) {
            return "日期格式无效，请使用 ISO 日期。";
        }
    }
}
