package com.metricplatform.runtimeimpl.agent;

/** 执行拦截器链中的下一次模型调用。 */
@FunctionalInterface
public interface ModelCallHandler {
    ModelResponse call(ModelRequest request);
}
