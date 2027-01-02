package com.dataagent.tool.git;

import com.dataagent.model.account.AccountToolContext;
import com.dataagent.model.tool.AgentTool;
import java.util.Map;

import com.dataagent.tool.git.helpers.GitToolContext;
import org.springframework.ai.chat.model.ToolContext;

final class GitTestContext {
    static ToolContext forAccount(AccountToolContext account) {
        return new ToolContext(Map.of(
                AccountToolContext.TOOL_CONTEXT_KEY, account,
                AgentTool.SESSION_ID, "session",
                GitToolContext.CONTEXT_KEY, new GitToolContext(account, "session", null)));
    }
}
