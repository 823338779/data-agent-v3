package com.dataagent.tool.git;

import com.dataagent.model.account.AccountToolContext;
import com.dataagent.model.agent.ToolCallRequestContext;
import java.util.Map;
import java.util.UUID;
import org.springframework.ai.chat.model.ToolContext;

/** 同一轮 Git 工具共享首次访问仓库时建立的分支快照。 */
public final class GitToolContext {
    private static final String KEY = GitToolContext.class.getName();
    private final AccountToolContext account;
    private final String sessionId;
    private GitRepository repository;

    private GitToolContext(AccountToolContext account, String sessionId) {
        this.account = account;
        this.sessionId = sessionId;
    }

    public static Map<String, Object> forTurn(AccountToolContext account, String sessionId) {
        return Map.of(AccountToolContext.KEY, account, ToolCallRequestContext.SESSION_ID, sessionId,
                KEY, new GitToolContext(account, sessionId));
    }

    static GitToolContext from(ToolContext context) {
        if (context != null && context.getContext().get(KEY) instanceof GitToolContext turn
                && turn.account.equals(context.getContext().get(AccountToolContext.KEY))
                && turn.sessionId.equals(context.getContext().get(ToolCallRequestContext.SESSION_ID))
                && !turn.sessionId.isBlank()) {
            return turn;
        }
        throw new GitRepository.Failure("MISSING_TOOL_CONTEXT", "请从聊天轮次调用该工具。");
    }

    UUID userId() { return account.userId(); }

    String sessionId() { return sessionId; }

    synchronized GitRepository repository(GitRepositoryFactory factory) {
        if (repository == null) {
            repository = factory.create(account, sessionId);
        }
        return repository;
    }

    synchronized void refresh(String repositoryName, String branch) {
        if (repository != null) {
            repository.refresh(repositoryName, branch);
        }
    }
}
