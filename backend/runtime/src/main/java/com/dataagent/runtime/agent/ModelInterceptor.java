package com.dataagent.runtime.agent;

import com.dataagent.runtime.agent.interceptor.Interceptor;

/** 包裹模型调用，可改写请求、替换响应、短路或重试。 */
public abstract class ModelInterceptor implements Interceptor {
    public abstract ModelResponse interceptModel(ModelRequest request, ModelCallHandler handler);
}
