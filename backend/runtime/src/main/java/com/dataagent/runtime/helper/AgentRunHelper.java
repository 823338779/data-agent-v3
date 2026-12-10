package com.dataagent.runtime.helper;

import java.util.function.Consumer;

import com.dataagent.model.agent.AgentEvent;
import com.dataagent.model.agent.AgentEventTypeEnum;
import com.dataagent.model.agent.AgentRunContext;
import com.dataagent.model.agent.AgentTerminalStatus;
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
public final class AgentRunHelper {
    private static final Logger log = LoggerFactory.getLogger(ReactAgent.class);

    private AgentRunHelper() {}

    public static void logFailure(RuntimeException failure) {
        log.warn("对话运行异常：{}", failure.getClass().getSimpleName());
    }

    public static void publish(Consumer<AgentEvent> events, AgentEventTypeEnum type, String sessionId, int modelIteration,
                               String text, AgentToolCall tool, AgentTerminalStatus status) {
        events.accept(new AgentEvent(type, sessionId, modelIteration, text, tool, status, null));
    }

    public static ToolCallLifecycleListener sseToolListener(Consumer<AgentEvent> events) {
        return new ToolCallLifecycleListener() {
            @Override
            public void beforeToolCall(ToolInvocation invocation) {
                AssistantMessage.ToolCall call = invocation.call();
                AgentRunContext context = invocation.context();
                publish(events, AgentEventTypeEnum.TOOL_STARTED, context.sessionId(), context.modelIteration(), null,
                        new AgentToolCall(call.id(), call.name(), call.arguments(), null, false, null), null);
            }

            @Override
            public void afterToolCall(ToolCallOutcome outcome) {
                if (outcome.status() != ToolCallOutcome.Status.RECEIPT_COMMITTED) return;
                ToolInvocation invocation = outcome.invocation();
                AssistantMessage.ToolCall call = invocation.call();
                AgentRunContext context = invocation.context();
                ToolResultPart receipt = outcome.receipt();
                publish(events, AgentEventTypeEnum.TOOL_COMPLETED, context.sessionId(), context.modelIteration(), null,
                        new AgentToolCall(call.id(), call.name(), call.arguments(), receipt.toToolResponse().responseData(),
                                receipt.isError(), outcome.durationMs()), null);
            }
        };
    }
}
