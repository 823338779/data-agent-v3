package com.dataagent.tool.git;

import com.dataagent.model.git.GitRepositoryException;
import com.dataagent.model.git.GitRepositoryBranch;
import com.dataagent.model.account.AccountToolContext;
import com.dataagent.model.tool.AgentTool;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.experimental.Accessors;
import org.springframework.ai.chat.model.ToolContext;

/** 同一轮 Git 工具共享首次访问仓库时建立的分支快照。 */
public final class GitToolContext {
    public static final String DEFAULT_BRANCH = "main";
    public static final String SELECTION = "gitBranch";
    private static final String KEY = GitToolContext.class.getName();
    private final AccountToolContext account;
    @Getter(AccessLevel.PACKAGE)
    @Accessors(fluent = true)
    private final String sessionId;
    private GitRepositoryBranch boundBranch;
    private GitRepository repository;

    private GitToolContext(AccountToolContext account, String sessionId, GitRepositoryBranch boundBranch) {
        this.account = account;
        this.sessionId = sessionId;
        this.boundBranch = boundBranch;
    }

    public static Map<String, Object> forTurn(AccountToolContext account, String sessionId) {
        return forTurn(account, sessionId, null);
    }

    public static Map<String, Object> forTurn(AccountToolContext account, String sessionId, GitRepositoryBranch selection) {
        Map<String, Object> turn = new HashMap<>();
        turn.put(AccountToolContext.TOOL_CONTEXT_KEY, account);
        turn.put(AgentTool.SESSION_ID, sessionId);
        GitRepositoryBranch initial = selection != null ? selection
                : account.repositoryName() == null || account.repositoryName().isBlank() ? null
                : new GitRepositoryBranch(account.repositoryName(), DEFAULT_BRANCH);
        turn.put(KEY, new GitToolContext(account, sessionId, initial));
        if (selection != null) {
            turn.put(SELECTION, selection);
        }
        return turn;
    }

    public static void bindBranch(Map<String, Object> turn, GitRepositoryBranch branch) {
        turn.put(SELECTION, branch);
        if (turn.get(KEY) instanceof GitToolContext gitToolContext) {
            gitToolContext.boundBranch = branch;
        }
    }

    public static GitRepositoryBranch boundBranch(Map<String, Object> turn) {
        return turn != null && turn.get(SELECTION) instanceof GitRepositoryBranch branch ? branch : null;
    }

    static GitToolContext from(ToolContext context) {
        if (context != null && context.getContext().get(KEY) instanceof GitToolContext gitToolContext
                && gitToolContext.account.equals(context.getContext().get(AccountToolContext.TOOL_CONTEXT_KEY))
                && gitToolContext.sessionId.equals(context.getContext().get(AgentTool.SESSION_ID))
                && !gitToolContext.sessionId.isBlank()) {
            return gitToolContext;
        }
        throw new GitRepositoryException("MISSING_TOOL_CONTEXT", "请从聊天轮次调用该工具。");
    }

    UUID userId() { return account.userId(); }

    synchronized GitRepository repository(GitRepositoryFactory factory) {
        if (repository == null) {
            repository = factory.create(account, sessionId, boundBranch);
        }
        return repository;
    }

    synchronized void refresh() {
        if (repository != null) {
            repository.refresh();
        }
    }
}
