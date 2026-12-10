package com.dataagent.model.agent;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.ai.chat.model.ToolContext;

/** 标识一次 Agent 运行及其当前轮次的不可变上下文，供扩展点和工具调用共享。 */
public record AgentRunContext(
        String sessionId,
        String runId,
        String agentName,
        int modelIteration,
        int assistantMessageSequence,
        Map<String, Object> toolContextValues) {

    public static final String SESSION_ID = "sessionId";
    public static final String RUN_ID = "runId";
    public static final String AGENT_NAME = "agentName";
    public static final String MODEL_ITERATION = "modelIteration";
    public static final String ASSISTANT_MESSAGE_SEQUENCE = "assistantMessageSequence";

    public AgentRunContext {
        toolContextValues = Collections.unmodifiableMap(new LinkedHashMap<>(toolContextValues));
    }

    public AgentRunContext withModelIteration(int modelIteration) {
        return new AgentRunContext(sessionId, runId, agentName, modelIteration, assistantMessageSequence, toolContextValues);
    }

    public AgentRunContext withAssistantMessageSequence(int assistantMessageSequence) {
        return new AgentRunContext(sessionId, runId, agentName, modelIteration, assistantMessageSequence, toolContextValues);
    }

    /** 构造传给 Spring AI ToolCallback 的 ToolContext，合并业务上下文与运行标识。 */
    public ToolContext toSpringToolContext() {
        Map<String, Object> values = new LinkedHashMap<>(toolContextValues);
        values.put(SESSION_ID, sessionId);
        values.put(RUN_ID, runId);
        values.put(AGENT_NAME, agentName);
        values.put(MODEL_ITERATION, modelIteration);
        values.put(ASSISTANT_MESSAGE_SEQUENCE, assistantMessageSequence);
        return new ToolContext(values);
    }
}
