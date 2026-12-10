package com.dataagent.runtime.hook;

/** 运行时扩展钩子的统一命名与排序契约。 */
public interface Hook {
    String getName();

    default int getOrder() { return 0; }
}
