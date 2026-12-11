package com.dataagent.runtime.helper;

import com.dataagent.model.tool.CompletionStatus;
import java.util.function.Consumer;
import com.dataagent.model.agent.AgentEvent;
import com.dataagent.model.agent.AgentEventType;
import com.dataagent.model.agent.AgentRunContext;
import com.dataagent.model.agent.AgentToolCall;
import com.dataagent.model.tool.ToolCallLifecycleListener;
import com.dataagent.model.tool.ToolCallOutcome;
import com.dataagent.model.tool.ToolInvocation;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.part.ToolResultPart;

final class SseToolCallLifecycleListener implements ToolCallLifecycleListener {
    private final Consumer<AgentEvent> eventConsumer;

    SseToolCallLifecycleListener(Consumer<AgentEvent> eventConsumer) {
        this.eventConsumer = eventConsumer;
    }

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
        if (outcome.completionStatus() != CompletionStatus.RECEIPT_COMMITTED) return;
        ToolInvocation invocation = outcome.invocation();
        AssistantMessage.ToolCall call = invocation.toolCall();
        AgentRunContext runContext = invocation.runContext();
        ToolResultPart receipt = outcome.receipt();
        eventConsumer.accept(AgentEvent.tool(AgentEventType.TOOL_COMPLETED, runContext.sessionId(), runContext.modelIteration(),
                new AgentToolCall(call.id(), call.name(), call.arguments(), receipt.toToolResponse().responseData(),
                        receipt.isError(), outcome.durationMs())));
    }
}
