package com.metricplatform.runtimeimpl.helper;

import com.metricplatform.runtimeimpl.agent.AgentEvent;
import com.metricplatform.runtimeimpl.agent.AgentEventTypeEnum;
import com.metricplatform.runtimeimpl.agent.AgentTerminalStatus;
import com.metricplatform.runtimeimpl.agent.AgentToolCall;
import com.metricplatform.runtimeimpl.agent.ReactAgent;
import com.metricplatform.runtimeimpl.agent.ToolCallLifecycleListener;
import com.metricplatform.runtimeimpl.agent.ToolCallOutcome;
import com.metricplatform.runtimeimpl.agent.ToolCallRequestContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.chat.model.ToolContext;
import reactor.core.publisher.FluxSink;

/** 处理本轮 Agent 的取消信号、流式事件和异常日志。 */
public final class AgentRunHelper {
    private static final Logger log = LoggerFactory.getLogger(ReactAgent.class);

    private AgentRunHelper() {}

    public static void logFailure(RuntimeException failure) {
        log.warn("对话运行异常：{}", failure.getClass().getSimpleName());
    }

    public static boolean isCancelled(FluxSink<AgentEvent> sink) {
        return sink.isCancelled() || Thread.currentThread().isInterrupted();
    }

    public static void publish(FluxSink<AgentEvent> sink, AgentEventTypeEnum type, String sessionId, int modelIteration,
                               String text, AgentToolCall tool, AgentTerminalStatus status) {
        if (!sink.isCancelled()) {
            sink.next(new AgentEvent(type, sessionId, modelIteration, text, tool, status, null));
        }
    }

    public static ToolCallLifecycleListener sseToolListener(FluxSink<AgentEvent> sink) {
        return new ToolCallLifecycleListener() {
            @Override
            public void beforeToolCall(ToolCallRequestContext request, ToolContext context) {
                AssistantMessage.ToolCall call = request.getToolCall();
                publish(sink, AgentEventTypeEnum.TOOL_STARTED, request.getSessionId(), request.getModelIteration(), null,
                        new AgentToolCall(call.id(), call.name(), call.arguments(), null, false, null), null);
            }

            @Override
            public void afterToolCall(ToolCallRequestContext request, ToolContext context, ToolCallOutcome outcome) {
                if (outcome.getStatus() != ToolCallOutcome.Status.RECEIPT_COMMITTED) return;
                AssistantMessage.ToolCall call = request.getToolCall();
                ToolResultPart receipt = outcome.getReceipt();
                publish(sink, AgentEventTypeEnum.TOOL_COMPLETED, request.getSessionId(), request.getModelIteration(), null,
                        new AgentToolCall(call.id(), call.name(), call.arguments(), receipt.toToolResponse().responseData(),
                                receipt.isError(), outcome.getDurationMs()), null);
            }
        };
    }
}
