package com.dataagent.model.agent;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.chat.UserAnswer;
import java.util.HashMap;
import java.util.Map;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.experimental.Accessors;
import org.springframework.ai.tool.ToolCallback;

/** 一次聊天或节点访问的扩展上下文。attributes 只在本次执行中共享，不进入检查点。 */
@Getter
@RequiredArgsConstructor
@Accessors(fluent = true)
public final class AgentRunContext {
    public static final String SESSION_ID = "sessionId";
    public static final String RUN_ID = "runId";
    public static final String AGENT_NAME = "agentName";
    public static final String MODEL_ITERATION = "modelIteration";
    public static final String ASSISTANT_MESSAGE_SEQUENCE = "assistantMessageSequence";
    public static final String TOOL_CALL_ID = "toolCallId";

    private final AccountIdentity identity;
    private final String sessionId;
    private final String runId;
    private final String agentName;
    private final Map<String, Object> toolContextValues;
    private final Map<String, ToolCallback> tools;
    private final AgentState state;
    /** 供扩展使用的输入。聊天取用户原文，节点取首个非空模板字段值或完整指令，节点恢复时为 null。 */
    private final String agentInput;
    private final UserAnswer answer;
    private final boolean inWorkflow;
    private final Map<String, Object> attributes = new HashMap<>();
}
