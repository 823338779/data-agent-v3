package com.dataagent.runtime.hook;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AgentState;
import com.dataagent.model.chat.UserAnswer;
import com.dataagent.model.tool.AgentTool;
import com.dataagent.model.tool.ToolExecutionResult;
import com.dataagent.model.workflow.WorkflowHandoff;
import java.util.Map;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.model.tool.ToolCallingChatOptions;

/**
 * 注册为 Spring Bean，按 @Order 正序进入、逆序退出。每次聊天或节点访问独立触发，恢复也算一次访问。
 * 恢复时 beforeAgent 的 answer 提供本次答复。正常退出包括待答和交接，可从 state.pendingQuestion() 和 handoff 区分。
 * afterModel 在回复写入工作状态后触发，afterToolCall 在工具返回、回执持久化前触发。执行中断时触发 onError。
 */
public interface Hook {
    default void beforeAgent(AccountIdentity identity, String sessionId, Map<String, AgentTool> tools,
            String agentInput, UserAnswer answer, Map<String, Object> attributes) {}
    default void afterAgent(AgentState state, WorkflowHandoff handoff) {}

    default void beforeModel(AccountIdentity identity, AgentState state, ToolCallingChatOptions options) {}
    default void afterModel(AgentState state) {}

    default void beforeToolCall(AgentState state, ToolCall call) {}
    default void afterToolCall(AgentState state, ToolCall call, ToolExecutionResult result) {}

    default void onError(AgentState state, RuntimeException failure) {}
}
