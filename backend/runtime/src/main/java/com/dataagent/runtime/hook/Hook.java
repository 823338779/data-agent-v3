package com.dataagent.runtime.hook;

/** 运行时扩展钩子的统一命名与排序契约。 */
public interface Hook {
    /** 返回钩子的唯一可读名称，用于日志与调试识别。 */
    String getName();

    /** 返回执行优先级，数值越小越先执行 before、越晚执行 after，默认为 0。 */
    default int getOrder() { return 0; }
}
