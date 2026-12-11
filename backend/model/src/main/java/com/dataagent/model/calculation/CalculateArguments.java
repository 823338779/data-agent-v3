package com.dataagent.model.calculation;

import java.math.BigDecimal;
import org.springframework.ai.tool.annotation.ToolParam;

public record CalculateArguments(
        @ToolParam(description = "ADD、SUBTRACT、MULTIPLY 或 DIVIDE") ArithmeticOperation operation,
        @ToolParam(description = "左侧数值") BigDecimal left,
        @ToolParam(description = "右侧数值") BigDecimal right) { }
