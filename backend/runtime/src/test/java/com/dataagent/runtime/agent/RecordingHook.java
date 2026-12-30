package com.dataagent.runtime.agent;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AgentLoopState;
import com.dataagent.model.agent.ReactRunScope;
import com.dataagent.model.chat.UserAnswer;
import com.dataagent.model.tool.AgentTool;
import com.dataagent.model.tool.ToolExecutionResult;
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
            UserAnswer answer, Map<String, Object> attributes) {
        trace.add(order + "+agent");
        answers.add(answer);
        attributes.put("session", sessionId);
    }

    @Override
    public void beforeModel(RunExecution run, AgentLoopState state, ToolCallingChatOptions options, ReactRunScope scope) {
        trace.add(order + "+model");
    }

    @Override
    public void afterModel(AgentLoopState state) {
        trace.add(order + "-model");
    }

    @Override
    public void beforeToolCall(AgentLoopState state, ToolCall call) {
        trace.add(order + "+" + call.name());
    }

    @Override
    public void afterToolCall(AgentLoopState state, ToolCall call, ToolExecutionResult result) {
        trace.add(order + "-" + call.name());
    }

    @Override
    public void afterAgent(AgentLoopState state) {
        trace.add(order + "-agent");
    }

    @Override
    public void onError(AgentLoopState state, RuntimeException failure) {
        trace.add(order + "-error");
    }
}
