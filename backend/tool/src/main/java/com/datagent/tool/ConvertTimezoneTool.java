package com.datagent.tool;

import org.springframework.ai.chat.messages.part.ToolResultPart;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;
import static com.datagent.tool.CurrentTimeTool.TIMESTAMP;
import static com.datagent.tool.ToolInvocation.SUMMARY;

@Component
public class ConvertTimezoneTool {
    public static final String NAME = "convert_timezone";
    private static final String HELP = "将已知时间戳换算到目标时区，timestamp 和 timezone 均必填。用户已给出带偏移的时间时直接换算。";
    private static final String ZONE = "timezone";
    /** 模型传入的时间戳与目标时区的格式。 */
    private static final String TIMESTAMP_HELP = "用户指定或工具返回的 ISO 8601 时间戳，保留 Z 或 UTC 偏移。";
    private static final String ZONE_HELP = "目标地点的 IANA 时区名，例如东京用 Asia/Tokyo。";

    @Tool(name = NAME, description = HELP, resultConverter = ToolInvocation.ReceiptConverter.class)
    public ToolResultPart convertTimezone(@ToolParam(description = TIMESTAMP_HELP) String timestamp,
                                   @ToolParam(description = ZONE_HELP) String timezone, ToolContext context) {
        // 在开始事件前校验偏移与时区，换算保持同一瞬间。
        ToolInvocation call = ToolInvocation.from(context);
        OffsetDateTime instant;
        ZoneId zone;
        try {
            instant = OffsetDateTime.parse(timestamp);
            zone = ZoneId.of(timezone);
        } catch (DateTimeException invalid) {
            throw new ToolInputException("无效的工具参数，请检查时间戳的 UTC 偏移和目标时区");
        }
        // 摘要和工具字段使用同一换算结果。
        call.started();
        String converted = instant.atZoneSameInstant(zone).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
        return call.success(Map.of(TIMESTAMP, converted, ZONE, zone.getId(), SUMMARY, converted));
    }
}
