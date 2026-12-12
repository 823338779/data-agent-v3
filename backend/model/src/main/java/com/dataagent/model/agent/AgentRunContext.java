package com.dataagent.model.agent;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.chat.UserAnswer;
import java.util.HashMap;
import java.util.Map;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.experimental.Accessors;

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

    private final AccountIdentity identity;
    private final String sessionId;
    private final String runId;
    private final String agentName;
    private final Map<String, Object> toolContextValues;
    private final AgentState state;
    private final String retrievalQuery;
    private final UserAnswer answer;
    private final Map<String, Object> attributes = new HashMap<>();
}
