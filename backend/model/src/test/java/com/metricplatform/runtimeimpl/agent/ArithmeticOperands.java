package com.metricplatform.runtimeimpl.agent;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 算术工具回调测试使用的两个整型操作数。 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ArithmeticOperands {
    /** 传给测试工具的左操作数。 */
    private int left;
    /** 传给测试工具的右操作数。 */
    private int right;
}
