package com.datagent.tool;

import org.springframework.ai.chat.messages.part.ToolResultPart;
import java.time.Clock;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.stereotype.Component;
import static com.datagent.tool.ToolInvocation.SUMMARY;

@Component
@RequiredArgsConstructor
public class CurrentTimeTool {
    public static final String NAME = "current_time";
    private static final String HELP = "查询当前 UTC 时间，参数为 {}。查询某地现在几点时先调用本工具，再将回执里的 timestamp 交给 convert_timezone。";
    static final String TIMESTAMP = "timestamp";
    /** 时钟由运行时注入，测试可固定当前瞬间。 */
    private final Clock clock;

    @Tool(name = NAME, description = HELP, resultConverter = ToolInvocation.ReceiptConverter.class)
    public ToolResultPart currentTime(ToolContext context) {
        // 同一次时钟读取同时作为时间字段与回执摘要。
        ToolInvocation call = ToolInvocation.from(context);
        call.started();
        String timestamp = clock.instant().toString();
        return call.success(Map.of(TIMESTAMP, timestamp, SUMMARY, timestamp));
    }
}
