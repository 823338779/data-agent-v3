package com.dataagent.runtime.interceptor;

/** 模型和工具拦截器的统一命名契约。 */
public interface Interceptor {
    /** 返回拦截器的唯一可读名称，便于日志定位与排查。 */
    String getName();
}
