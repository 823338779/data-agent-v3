package com.dataagent.model.agent;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.tool.AgentTool;
import java.util.HashMap;
import java.util.Map;

/** 一次已受理 Run 的不可变身份、会话、运行标识与工具上下文。 */
public record RunContext(AccountIdentity identity, String sessionId, String runId, Map<String, Object> toolContext) {
    public RunContext {
        Map<String, Object> values = new HashMap<>(toolContext);
        values.put(AgentTool.SESSION_ID, sessionId);
        values.put(AgentTool.RUN_ID, runId);
        toolContext = Map.copyOf(values);
    }
}
