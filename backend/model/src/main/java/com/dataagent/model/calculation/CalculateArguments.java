package com.dataagent.model.calculation;

import java.math.BigDecimal;
import org.springframework.ai.tool.annotation.ToolParam;

public record CalculateArguments(
        @ToolParam(description = "对 left 和 right 执行的运算，ADD 加、SUBTRACT 减、MULTIPLY 乘、DIVIDE 除。")
        ArithmeticOperation operation,
        @ToolParam(description = "左操作数，减法时为被减数，除法时为被除数。")
        BigDecimal left,
        @ToolParam(description = "右操作数，减法时为减数，除法时为除数且不能为零。")
        BigDecimal right) { }
