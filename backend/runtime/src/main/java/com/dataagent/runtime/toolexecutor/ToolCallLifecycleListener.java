package com.dataagent.runtime.toolexecutor;

import com.dataagent.model.agent.ToolCallOutcome;
import com.dataagent.model.agent.ToolCallRequestContext;

import org.springframework.ai.chat.model.ToolContext;

/** 按注册顺序同步接收工具调用前后的通知。Spring 应用可直接注册该接口的 Bean。 */
public interface ToolCallLifecycleListener {
    /** 即将解析工具名并处理请求；已经跳过的请求不会触发此方法。 */
    default void beforeToolCall(ToolCallRequestContext request, ToolContext context) {}

    /** 每条请求只通知一次最终结果。批次中尚未开始就被跳过的请求也在这里报告。 */
    default void afterToolCall(ToolCallRequestContext request, ToolContext context, ToolCallOutcome outcome) {}
}
