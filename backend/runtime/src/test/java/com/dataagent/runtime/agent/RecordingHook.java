package com.dataagent.runtime.agent;

import com.dataagent.model.agent.AgentRunContext;
import com.dataagent.model.agent.AgentState;
import com.dataagent.model.tool.ToolExecutionResult;
import com.dataagent.model.workflow.WorkflowHandoff;
import com.dataagent.runtime.hook.Hook;
import java.util.List;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.core.Ordered;

@RequiredArgsConstructor
final class RecordingHook implements Hook, Ordered {
    @Getter private final int order;
    private final List<String> trace;

    @Override
    public void beforeAgent(AgentRunContext context) {
        trace.add(order + "+agent");
        context.attributes().put("session", context.sessionId());
    }

    @Override
    public void beforeModel(AgentRunContext context, ToolCallingChatOptions options) {
        trace.add(order + "+model");
    }

    @Override
    public void afterModel(AgentRunContext context) {
        trace.add(order + "-model");
    }

    @Override
    public void beforeToolCall(AgentRunContext context, ToolCall call) {
        trace.add(order + "+" + call.name());
    }

    @Override
    public void afterToolCall(AgentRunContext context, ToolCall call, ToolExecutionResult result) {
        trace.add(order + "-" + call.name());
    }

    @Override
    public void afterAgent(AgentState state, WorkflowHandoff handoff) {
        trace.add(order + "-agent");
    }

    @Override
    public void onError(AgentRunContext context, RuntimeException failure) {
        trace.add(order + "-error");
    }
}
