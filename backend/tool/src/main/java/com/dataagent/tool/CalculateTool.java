//package com.dataagent.tool;
//
//import com.dataagent.model.calculation.CalculateArguments;
//import com.dataagent.model.calculation.CalculateResponse;
//import java.math.BigDecimal;
//import java.math.MathContext;
//
//import org.springframework.ai.chat.model.ToolContext;
//import org.springframework.ai.tool.definition.ToolDefinition;
//import org.springframework.ai.util.json.schema.JsonSchemaGenerator;
//import org.springframework.stereotype.Component;
//
///** 使用十进制数执行四则运算，除法采用 DECIMAL128 精度。 */
//@Component
//public final class CalculateTool extends AbstractTool<CalculateArguments, CalculateResponse> {
//    private static final String NAME = "calculate";
//    private static final String DESCRIPTION = "计算两个数的四则运算；复杂算式可分多次调用";
//
//    private static final ToolDefinition DEFINITION = ToolDefinition.builder()
//            .name(NAME).description(DESCRIPTION).inputSchema(JsonSchemaGenerator.generateForType(CalculateArguments.class))
//            .build();
//
//    @Override
//    public ToolDefinition getToolDefinition() {
//        return DEFINITION;
//    }
//
//    @Override
//    protected CalculateArguments parse(String input) {
//        return JSON_HELPER.fromJson(input, CalculateArguments.class);
//    }
//
//    @Override
//    public CalculateResponse execute(CalculateArguments calculation, ToolContext context) {
//        BigDecimal result = switch (calculation.operation()) {
//            case ADD -> calculation.left().add(calculation.right());
//            case SUBTRACT -> calculation.left().subtract(calculation.right());
//            case MULTIPLY -> calculation.left().multiply(calculation.right());
//            case DIVIDE -> calculation.left().divide(calculation.right(), MathContext.DECIMAL128);
//        };
//        return new CalculateResponse(result);
//    }
//
//    @Override
//    protected String serialize(CalculateResponse response) {
//        return JSON_HELPER.toJson(response.result());
//    }
//}
