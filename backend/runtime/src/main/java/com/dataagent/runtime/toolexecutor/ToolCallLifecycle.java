package com.dataagent.runtime.toolexecutor;

import java.util.List;
import java.util.function.ObjLongConsumer;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.tool.execution.ToolExecutionExceptionProcessor;

/** 调用方为当前工具批次提供的通知、异常处理和回执提交。 */
public record ToolCallLifecycle(List<ToolCallLifecycleListener> listeners,
        ToolExecutionExceptionProcessor exceptionProcessor, ObjLongConsumer<ToolResultPart> receiptWriter) {
    public ToolCallLifecycle {
        listeners = List.copyOf(listeners);
    }
}
