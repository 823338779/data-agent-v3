package com.dataagent.runtime.toolexecutor;

import com.dataagent.model.tool.ToolExecutionResult;
import com.dataagent.model.tool.ToolInvocation;
import java.util.List;
import com.dataagent.runtime.interceptor.ToolCallHandler;
import com.dataagent.runtime.interceptor.ToolInterceptor;

final class RecordingToolInterceptor implements ToolInterceptor {
    private final String name;
    private final List<String> lifecycleEvents;

    RecordingToolInterceptor(String name, List<String> lifecycleEvents) {
        this.name = name;
        this.lifecycleEvents = lifecycleEvents;
    }

    @Override
    public String getName() { return name; }

    @Override
    public ToolExecutionResult interceptToolCall(ToolInvocation invocation, ToolCallHandler next) {
        lifecycleEvents.add("intercept:" + invocation.toolCall().name());
        return next.call(invocation);
    }
}
