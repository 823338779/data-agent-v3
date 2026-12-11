package com.dataagent.tool.git;

import com.dataagent.model.git.GitRepositoryException;
import com.dataagent.model.account.AccountToolContext;
import com.dataagent.model.agent.AgentRunContext;
import java.util.Map;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.experimental.Accessors;
import org.springframework.ai.chat.model.ToolContext;

/** 同一轮 Git 工具共享首次访问仓库时建立的分支快照。 */
public final class GitToolContext {
    private static final String KEY = GitToolContext.class.getName();
    private final AccountToolContext account;
    @Getter(AccessLevel.PACKAGE)
    @Accessors(fluent = true)
    private final String sessionId;
    private GitRepository repository;

    private GitToolContext(AccountToolContext account, String sessionId) {
        this.account = account;
        this.sessionId = sessionId;
    }

    public static Map<String, Object> forTurn(AccountToolContext account, String sessionId) {
        return Map.of(AccountToolContext.TOOL_CONTEXT_KEY, account, AgentRunContext.SESSION_ID, sessionId,
                KEY, new GitToolContext(account, sessionId));
    }

    static GitToolContext from(ToolContext context) {
        if (context != null && context.getContext().get(KEY) instanceof GitToolContext gitToolContext
                && gitToolContext.account.equals(context.getContext().get(AccountToolContext.TOOL_CONTEXT_KEY))
                && gitToolContext.sessionId.equals(context.getContext().get(AgentRunContext.SESSION_ID))
                && !gitToolContext.sessionId.isBlank()) {
            return gitToolContext;
        }
        throw new GitRepositoryException("MISSING_TOOL_CONTEXT", "请从聊天轮次调用该工具。");
    }

    UUID userId() { return account.userId(); }

    synchronized GitRepository repository(GitRepositoryFactory factory) {
        if (repository == null) {
            repository = factory.create(account, sessionId);
        }
        return repository;
    }

    synchronized void refresh(String repositoryName, String branchName) {
        if (repository != null) {
            repository.refresh(repositoryName, branchName);
        }
    }
}
