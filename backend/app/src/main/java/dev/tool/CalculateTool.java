package dev.tool;

import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.util.json.JsonParser;
import org.springframework.ai.util.json.schema.JsonSchemaGenerator;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.MathContext;

/** 对两个十进制操作数执行四则运算。 */
@Component
public final class CalculateTool implements ToolCallback {
    /** 注册给 Agent 的工具名称。 */
    private static final String NAME = "calculate";
    /** 为模型说明操作数与支持的运算。 */
    private static final String DESCRIPTION = """
            对两个十进制数执行四则运算。left 是左操作数，right 是右操作数。
            operation 从 ADD、SUBTRACT、MULTIPLY、DIVIDE 中选择。
            """;
    /** 统一的小数精度与舍入规则，除法遇到循环小数也能返回结果。 */
    private static final MathContext DECIMAL_PRECISION = MathContext.DECIMAL128;

    /** operation 为四则运算类型，left 与 right 分别为左右操作数。 */
    private record Calculation(Operation operation, BigDecimal left, BigDecimal right) { }

    private enum Operation {
        ADD, SUBTRACT, MULTIPLY, DIVIDE
    }

    /** 提供给模型的名称、描述和 JSON 入参结构。 */
    private static final ToolDefinition DEFINITION = ToolDefinition.builder()
            .name(NAME).description(DESCRIPTION).inputSchema(JsonSchemaGenerator.generateForType(Calculation.class))
            .build();

    @Override
    public ToolDefinition getToolDefinition() {
        return DEFINITION;
    }

    @Override
    public String call(String toolInput) {
        // 将模型传入的参数解码为业务输入，再把结果编码回工具响应。
        Calculation query = JsonParser.fromJson(toolInput, Calculation.class);
        return JsonParser.toJson(execute(query));
    }

    @Override
    public String call(String toolInput, ToolContext toolContext) {
        // 此工具只使用模型传入的参数。
        return call(toolInput);
    }

    private static String execute(Calculation query) {
        // 预先处理缺少操作数和除数为零，再用十进制数执行四则运算。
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
    }
}
