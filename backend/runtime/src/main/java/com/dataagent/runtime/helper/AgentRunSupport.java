package com.dataagent.runtime.helper;

import java.util.function.Consumer;

import com.dataagent.model.agent.AgentEvent;
import com.dataagent.model.agent.AgentEventType;
import com.dataagent.model.agent.AgentRunContext;
import com.dataagent.model.agent.AgentToolCall;
import com.dataagent.runtime.agent.ReactAgent;
import com.dataagent.runtime.toolexecutor.ToolCallLifecycleListener;
import com.dataagent.runtime.toolexecutor.ToolCallOutcome;
import com.dataagent.runtime.toolexecutor.ToolInvocation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.part.ToolResultPart;

/** 处理本轮 Agent 的流式事件和异常日志。 */
public final class AgentRunSupport {
    /** 统一归口到 ReactAgent 日志器输出运行时告警。 */
    private static final Logger log = LoggerFactory.getLogger(ReactAgent.class);

    private AgentRunSupport() {}

    /** 仅记录异常类名，避免将敏感请求内容或用户数据直接打入日志。 */
    public static void logFailure(RuntimeException failure) {
        log.warn("对话运行异常：{}", failure.getClass().getSimpleName());
    }

    /** 创建内置的工具生命周期监听器，将工具开始与已落库完成事件实时推送到 SSE 流。 */
    public static ToolCallLifecycleListener sseToolListener(Consumer<AgentEvent> eventConsumer) {
        return new ToolCallLifecycleListener() {
            @Override
            public void beforeToolCall(ToolInvocation invocation) {
                AssistantMessage.ToolCall call = invocation.toolCall();
                AgentRunContext runContext = invocation.runContext();
                eventConsumer.accept(AgentEvent.tool(AgentEventType.TOOL_STARTED, runContext.sessionId(), runContext.modelIteration(),
                        new AgentToolCall(call.id(), call.name(), call.arguments(), null, false, null)));
            }

            @Override
            public void afterToolCall(ToolCallOutcome outcome) {
                // 只有回执已正式提交落库的工具调用才推送 TOOL_COMPLETED，避免未提交状态泄露给前端。
                if (outcome.completionStatus() != ToolCallOutcome.CompletionStatus.RECEIPT_COMMITTED) return;
                ToolInvocation invocation = outcome.invocation();
                AssistantMessage.ToolCall call = invocation.toolCall();
                AgentRunContext runContext = invocation.runContext();
                ToolResultPart receipt = outcome.receipt();
                eventConsumer.accept(AgentEvent.tool(AgentEventType.TOOL_COMPLETED, runContext.sessionId(), runContext.modelIteration(),
                        new AgentToolCall(call.id(), call.name(), call.arguments(), receipt.toToolResponse().responseData(),
                                receipt.isError(), outcome.durationMs())));
            }
        };
    }
}
