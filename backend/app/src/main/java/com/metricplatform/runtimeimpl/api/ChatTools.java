package com.metricplatform.runtimeimpl.api;

import java.math.BigDecimal;
import java.math.MathContext;
import java.time.ZonedDateTime;
import java.time.ZoneId;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

/**
 * 可真实执行的基础工具，不依赖虚构天气、搜索或其他外部数据。
 */
public class ChatTools {

    @Tool(name = "calculate", description = "计算两个数的四则运算；复杂算式可分多次调用")
    public BigDecimal calculate(@ToolParam(description = "ADD、SUBTRACT、MULTIPLY 或 DIVIDE") ArithmeticOperation operation,
            @ToolParam(description = "左侧数值") BigDecimal left,
            @ToolParam(description = "右侧数值") BigDecimal right) {
        return switch (operation) {
            case ADD -> left.add(right);
            case SUBTRACT -> left.subtract(right);
            case MULTIPLY -> left.multiply(right);
            case DIVIDE -> left.divide(right, MathContext.DECIMAL128);
        };
    }

    @Tool(name = "currentTime", description = "查询指定 IANA 时区的真实当前时间")
    public String currentTime(@ToolParam(description = "IANA 时区，例如 Asia/Shanghai 或 UTC") String zoneId) {
        return ZonedDateTime.now(ZoneId.of(zoneId)).toString();
    }

    /** calculate 工具接受的四种运算，枚举值同时用于模型的参数描述。 */
    public enum ArithmeticOperation {
        ADD,
        SUBTRACT,
        MULTIPLY,
        DIVIDE
    }
}
