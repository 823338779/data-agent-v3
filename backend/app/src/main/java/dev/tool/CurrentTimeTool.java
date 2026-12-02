package dev.tool;

import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.function.FunctionToolCallback;
import org.springframework.ai.tool.metadata.ToolMetadata;
import org.springframework.stereotype.Component;

import java.time.DateTimeException;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;

/** 获取指定时区的当前时间。 */
@Component
public final class CurrentTimeTool implements ToolCallback {
    /** 注册给 Agent 的工具名称。 */
    private static final String NAME = "current_time";
    /** 为模型说明工具用途和时区参数。 */
    private static final String DESCRIPTION = "获取指定 IANA 时区的当前日期和时间。zone 示例：Asia/Tokyo。";

    /** zone 为要查询当前时间的 IANA 时区名称。 */
    private record TimeQuery(String zone) { }

    /** 复用 Spring AI 的参数解码、工具定义和结果编码。 */
    private final ToolCallback delegate = FunctionToolCallback.builder(NAME, CurrentTimeTool::execute)
            .description(DESCRIPTION).inputType(TimeQuery.class).build();

    @Override
    public ToolDefinition getToolDefinition() {
        return delegate.getToolDefinition();
    }

    @Override
    public ToolMetadata getToolMetadata() {
        return delegate.getToolMetadata();
    }

    @Override
    public String call(String toolInput) {
        return delegate.call(toolInput);
    }

    @Override
    public String call(String toolInput, ToolContext toolContext) {
        return delegate.call(toolInput, toolContext);
    }

    private static String execute(TimeQuery query) {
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
