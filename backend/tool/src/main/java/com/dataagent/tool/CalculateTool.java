package com.dataagent.tool;

import java.math.BigDecimal;
import java.math.MathContext;

import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.util.JsonHelper;
import org.springframework.ai.util.json.schema.JsonSchemaGenerator;
import org.springframework.stereotype.Component;

/** 使用十进制数执行四则运算，除法采用 DECIMAL128 精度。 */
@Component
public final class CalculateTool implements ToolCallback {
    private static final JsonHelper JSON_HELPER = new JsonHelper();
    private static final String NAME = "calculate";
    private static final String DESCRIPTION = "计算两个数的四则运算；复杂算式可分多次调用";

    /** 运算枚举同时约束模型可传入的 operation 值。 */
    private enum ArithmeticOperation { ADD, SUBTRACT, MULTIPLY, DIVIDE }

    private record CalculateArguments(
            @ToolParam(description = "ADD、SUBTRACT、MULTIPLY 或 DIVIDE") ArithmeticOperation operation,
            @ToolParam(description = "左侧数值") BigDecimal left,
            @ToolParam(description = "右侧数值") BigDecimal right) { }

    private static final ToolDefinition DEFINITION = ToolDefinition.builder()
            .name(NAME).description(DESCRIPTION).inputSchema(JsonSchemaGenerator.generateForType(CalculateArguments.class))
            .build();

    @Override
    public ToolDefinition getToolDefinition() {
        return DEFINITION;
    }

    @Override
    public String call(String toolInput) {
        CalculateArguments calculation = JSON_HELPER.fromJson(toolInput, CalculateArguments.class);
        return JSON_HELPER.toJson(execute(calculation));
    }

    @Override
    public String call(String toolInput, ToolContext toolContext) {
        return call(toolInput);
    }

    private static BigDecimal execute(CalculateArguments calculation) {
        return switch (calculation.operation()) {
            case ADD -> calculation.left().add(calculation.right());
            case SUBTRACT -> calculation.left().subtract(calculation.right());
            case MULTIPLY -> calculation.left().multiply(calculation.right());
            case DIVIDE -> calculation.left().divide(calculation.right(), MathContext.DECIMAL128);
        };
    }
}
