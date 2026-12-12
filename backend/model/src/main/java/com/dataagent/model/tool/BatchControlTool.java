package com.dataagent.model.tool;

import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.tool.ToolCallback;

/** 能返回显式批次控制流结果的工具契约，由 ToolBatchExecutor 统一调度执行。 */
public interface BatchControlTool extends ToolCallback {
    /** 执行单次工具调用并返回统一执行结果；参数不合法时抛出异常，由执行器收敛为错误回执。 */
    ToolExecutionResult execute(ToolCall call);

    @Override
    default String call(String toolInput) {
        throw new UnsupportedOperationException(getToolDefinition().name() + " 是控制流工具，必须通过 BatchControlTool#execute 执行");
    }
}
