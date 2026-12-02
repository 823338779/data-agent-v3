package dev.tool;

import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.function.FunctionToolCallback;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.math.BigDecimal;
import java.math.MathContext;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;

/** 注册对话 Agent 可调用的本地工具。 */
@Configuration(proxyBeanMethods = false)
public class ChatTools {
    private static final String CURRENT_TIME = "current_time";
    private static final String CONVERT_TIME_ZONE = "convert_time_zone";
    private static final String DAYS_BETWEEN = "days_between";
    private static final String CALCULATE = "calculate";
    private static final String TIME_DESCRIPTION = "获取指定 IANA 时区的当前日期和时间。zone 示例：Asia/Tokyo。";
    private static final String CONVERT_DESCRIPTION = """
            把 dateTime 换算到 targetZone。dateTime 需包含 ISO 8601 时区偏移，例如 2026-12-02T23:30:00-05:00；
            targetZone 使用 IANA 时区名称，例如 Asia/Tokyo。
            """;
    private static final String DAYS_DESCRIPTION = """
            计算从 startDate 到 endDate 相隔的天数，输入使用 ISO 日期，例如 2024-02-29。
            同一天返回 0，结束日期早于开始日期时返回负数。
            """;
    private static final String CALCULATE_DESCRIPTION = """
            对两个十进制数执行四则运算。left 是左操作数，right 是右操作数。
            operation 从 ADD、SUBTRACT、MULTIPLY、DIVIDE 中选择。
            """;
    /** 统一的小数精度与舍入规则，除法遇到循环小数也能返回结果。 */
    private static final MathContext DECIMAL_PRECISION = MathContext.DECIMAL128;

    /** zone 为要查询当前时间的 IANA 时区名称。 */
    public record TimeQuery(String zone) { }
    /** dateTime 为带偏移的原时间，targetZone 为目标 IANA 时区名称。 */
    public record TimeZoneQuery(String dateTime, String targetZone) { }
    /** startDate 与 endDate 是用于计算日期差的起止日期。 */
    public record DateRange(String startDate, String endDate) { }
    /** operation 为四则运算类型，left 与 right 分别为左右操作数。 */
    public record Calculation(Operation operation, BigDecimal left, BigDecimal right) { }

    public enum Operation {
        ADD, SUBTRACT, MULTIPLY, DIVIDE
    }

    @Bean
    ToolCallback currentTimeTool() {
        // 按用户城市对应的 IANA 时区读取当前时间，输出包含偏移和时区名。
        return FunctionToolCallback.builder(CURRENT_TIME, (TimeQuery query) -> {
            if (query.zone() == null || query.zone().isBlank()) {
                return "请提供 IANA 时区名称。";
            }
            try {
                return ZonedDateTime.now(ZoneId.of(query.zone())).format(DateTimeFormatter.ISO_ZONED_DATE_TIME);
            } catch (DateTimeException ex) {
                return "无法识别时区，请使用 IANA 时区名称。";
            }
        }).description(TIME_DESCRIPTION).inputType(TimeQuery.class).build();
    }

    @Bean
    ToolCallback convertTimeZoneTool() {
        // 保持同一时间点，按目标时区的夏令时与偏移规则计算当地时间。
        return FunctionToolCallback.builder(CONVERT_TIME_ZONE, (TimeZoneQuery query) -> {
            if (query.dateTime() == null || query.targetZone() == null) {
                return "请提供带偏移的日期时间和目标时区。";
            }
            try {
                return OffsetDateTime.parse(query.dateTime()).atZoneSameInstant(ZoneId.of(query.targetZone()))
                        .format(DateTimeFormatter.ISO_ZONED_DATE_TIME);
            } catch (DateTimeException ex) {
                return "日期时间或时区格式无效，请使用带偏移的 ISO 8601 时间和 IANA 时区名称。";
            }
        }).description(CONVERT_DESCRIPTION).inputType(TimeZoneQuery.class).build();
    }

    @Bean
    ToolCallback daysBetweenTool() {
        // 按日历日期计算有符号天数，覆盖闰日且避免时区对结果产生影响。
        return FunctionToolCallback.builder(DAYS_BETWEEN, (DateRange range) -> {
            if (range.startDate() == null || range.endDate() == null) {
                return "请提供开始日期和结束日期。";
            }
            try {
                long days = ChronoUnit.DAYS.between(LocalDate.parse(range.startDate()), LocalDate.parse(range.endDate()));
                return Long.toString(days);
            } catch (DateTimeException ex) {
                return "日期格式无效，请使用 ISO 日期。";
            }
        }).description(DAYS_DESCRIPTION).inputType(DateRange.class).build();
    }

    @Bean
    ToolCallback calculateTool() {
        // 用十进制数完成四则运算，预先处理缺少操作数和除数为零。
        return FunctionToolCallback.builder(CALCULATE, (Calculation query) -> {
            BigDecimal left = query.left();
            BigDecimal right = query.right();
            if (query.operation() == null || left == null || right == null) {
                return "请提供运算类型及两个数字。";
            }
            if (query.operation() == Operation.DIVIDE && right.signum() == 0) {
                return "除数不能为零。";
            }
            BigDecimal result = switch (query.operation()) {
                case ADD -> left.add(right, DECIMAL_PRECISION);
                case SUBTRACT -> left.subtract(right, DECIMAL_PRECISION);
                case MULTIPLY -> left.multiply(right, DECIMAL_PRECISION);
                case DIVIDE -> left.divide(right, DECIMAL_PRECISION);
            };
            return result.toString();
        }).description(CALCULATE_DESCRIPTION).inputType(Calculation.class).build();
    }
}
