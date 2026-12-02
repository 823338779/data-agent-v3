package dev.tool;

import java.math.BigDecimal;
import java.math.MathContext;
import java.util.function.Function;

/** 对两个十进制操作数执行四则运算。 */
public final class CalculateTool implements Function<CalculateTool.Calculation, String> {
    /** 注册给 Agent 的工具名称。 */
    public static final String NAME = "calculate";
    /** 为模型说明操作数与支持的运算。 */
    public static final String DESCRIPTION = """
            对两个十进制数执行四则运算。left 是左操作数，right 是右操作数。
            operation 从 ADD、SUBTRACT、MULTIPLY、DIVIDE 中选择。
            """;
    /** 统一的小数精度与舍入规则，除法遇到循环小数也能返回结果。 */
    private static final MathContext DECIMAL_PRECISION = MathContext.DECIMAL128;

    /** operation 为四则运算类型，left 与 right 分别为左右操作数。 */
    public record Calculation(Operation operation, BigDecimal left, BigDecimal right) { }

    public enum Operation {
        ADD, SUBTRACT, MULTIPLY, DIVIDE
    }

    @Override
    public String apply(Calculation query) {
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
