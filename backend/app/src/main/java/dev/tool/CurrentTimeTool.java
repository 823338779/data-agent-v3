package dev.tool;

import java.time.DateTimeException;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.function.Function;

/** 获取指定时区的当前时间。 */
public final class CurrentTimeTool implements Function<CurrentTimeTool.TimeQuery, String> {
    /** 注册给 Agent 的工具名称。 */
    public static final String NAME = "current_time";
    /** 为模型说明工具用途和时区参数。 */
    public static final String DESCRIPTION = "获取指定 IANA 时区的当前日期和时间。zone 示例：Asia/Tokyo。";

    /** zone 为要查询当前时间的 IANA 时区名称。 */
    public record TimeQuery(String zone) { }

    @Override
    public String apply(TimeQuery query) {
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
