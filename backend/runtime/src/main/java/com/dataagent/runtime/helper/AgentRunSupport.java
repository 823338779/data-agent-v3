package com.dataagent.runtime.helper;

import java.util.function.Consumer;

import com.dataagent.model.agent.AgentEvent;
import com.dataagent.model.agent.AgentEventType;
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
public final class AgentRunSupport {
    private static final Logger log = LoggerFactory.getLogger(ReactAgent.class);

    private AgentRunSupport() {}

    public static void logFailure(RuntimeException failure) {
        log.warn("对话运行异常：{}", failure.getClass().getSimpleName());
    }

    public static void publish(Consumer<AgentEvent> eventConsumer, AgentEventType type, String sessionId, int modelIteration,
                               String text, AgentToolCall tool, AgentTerminalStatus status) {
        eventConsumer.accept(new AgentEvent(type, sessionId, modelIteration, text, tool, status, null));
    }

    public static ToolCallLifecycleListener sseToolListener(Consumer<AgentEvent> eventConsumer) {
        return new ToolCallLifecycleListener() {
            @Override
            public void beforeToolCall(ToolInvocation invocation) {
                AssistantMessage.ToolCall call = invocation.toolCall();
                AgentRunContext runContext = invocation.runContext();
                publish(eventConsumer, AgentEventType.TOOL_STARTED, runContext.sessionId(), runContext.modelIteration(), null,
                        new AgentToolCall(call.id(), call.name(), call.arguments(), null, false, null), null);
            }

            @Override
            public void afterToolCall(ToolCallOutcome outcome) {
                if (outcome.completionStatus() != ToolCallOutcome.CompletionStatus.RECEIPT_COMMITTED) return;
                ToolInvocation invocation = outcome.invocation();
                AssistantMessage.ToolCall call = invocation.toolCall();
                AgentRunContext runContext = invocation.runContext();
                ToolResultPart receipt = outcome.receipt();
                publish(eventConsumer, AgentEventType.TOOL_COMPLETED, runContext.sessionId(), runContext.modelIteration(), null,
                        new AgentToolCall(call.id(), call.name(), call.arguments(), receipt.toToolResponse().responseData(),
                                receipt.isError(), outcome.durationMs()), null);
            }
        };
    }
}
