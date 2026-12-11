package com.dataagent.runtime.extension;

import java.util.List;
import com.dataagent.runtime.interceptor.ToolCallHandler;
import com.dataagent.runtime.interceptor.ToolInterceptor;
import com.dataagent.model.tool.ToolInvocation;
import org.springframework.ai.chat.messages.part.ToolResultPart;

final class RecordingToolInterceptor implements ToolInterceptor {
    private final String name;
    private final List<String> toolOrder;

    RecordingToolInterceptor(String name, List<String> toolOrder) {
        this.name = name;
        this.toolOrder = toolOrder;
    }

    @Override
    public String getName() { return name; }

    @Override
    public ToolResultPart interceptToolCall(ToolInvocation invocation, ToolCallHandler next) {
        toolOrder.add(name + "-before");
        ToolResultPart result = next.call(invocation);
        toolOrder.add(name + "-after");
        return result;
    }
}
