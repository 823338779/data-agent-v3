package dev.tool;

import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.function.FunctionToolCallback;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;

/** 按日历计算两个日期相隔的天数。 */
public final class DaysBetweenTool {
    /** 注册给 Agent 的工具名称。 */
    private static final String NAME = "days_between";
    /** 为模型说明日期参数格式和负数结果。 */
    private static final String DESCRIPTION = """
            计算从 startDate 到 endDate 相隔的天数，输入使用 ISO 日期，例如 2024-02-29。
            同一天返回 0，结束日期早于开始日期时返回负数。
            """;

    /** startDate 与 endDate 是用于计算日期差的起止日期。 */
    private record DateRange(String startDate, String endDate) { }

    private DaysBetweenTool() {
    }

    /** 提供可直接注册到 Agent 的工具回调。 */
    public static ToolCallback callback() {
        return FunctionToolCallback.builder(NAME, DaysBetweenTool::execute)
                .description(DESCRIPTION).inputType(DateRange.class).build();
    }

    private static String execute(DateRange range) {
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
