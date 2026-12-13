package com.dataagent.runtime.agent;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AgentState;
import com.dataagent.model.chat.UserAnswer;
import com.dataagent.model.tool.AgentTool;
import com.dataagent.model.tool.ToolExecutionResult;
import com.dataagent.model.workflow.WorkflowHandoff;
import com.dataagent.runtime.hook.Hook;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.core.Ordered;

@RequiredArgsConstructor
final class RecordingHook implements Hook, Ordered {
    @Getter private final int order;
    private final List<String> trace;
    final List<UserAnswer> answers = new ArrayList<>();

    @Override
    public void beforeAgent(AccountIdentity identity, String sessionId, Map<String, AgentTool> tools,
            String agentInput, UserAnswer answer, Map<String, Object> attributes) {
        trace.add(order + "+agent");
        answers.add(answer);
        attributes.put("session", sessionId);
    }

    @Override
    public void beforeModel(AccountIdentity identity, AgentState state, ToolCallingChatOptions options) {
        trace.add(order + "+model");
    }

    @Override
    public void afterModel(AgentState state) {
        trace.add(order + "-model");
    }

    @Override
    public void beforeToolCall(AgentState state, ToolCall call) {
        trace.add(order + "+" + call.name());
    }

    @Override
    public void afterToolCall(AgentState state, ToolCall call, ToolExecutionResult result) {
        trace.add(order + "-" + call.name());
    }

    @Override
    public void afterAgent(AgentState state, WorkflowHandoff handoff) {
        trace.add(order + "-agent");
    }

    @Override
    public void onError(AgentState state, RuntimeException failure) {
        trace.add(order + "-error");
    }
}
