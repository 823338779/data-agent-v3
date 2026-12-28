package com.dataagent.model.agent;

import com.dataagent.model.account.AccountIdentity;
import java.util.Map;

/** 一次已受理 Run 的不可变身份、会话、运行标识与工具上下文。 */
public record RunContext(AccountIdentity identity, String sessionId, String runId, Map<String, Object> toolContext) {
    public RunContext {
        toolContext = Map.copyOf(toolContext);
    }
}
