package com.dataagent.tool.git.helpers;

import com.dataagent.model.git.GitRepositoryException;
import com.dataagent.model.git.GitRepositoryBranch;
import com.dataagent.model.account.AccountToolContext;
import com.dataagent.model.tool.AgentTool;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.experimental.Accessors;
import org.springframework.ai.chat.model.ToolContext;

/** 同一轮 Git 工具共享首次访问仓库时建立的分支快照。 */
public final class GitToolContext {
    public static final String DEFAULT_BRANCH = "main";
    public static final String SELECTION = "gitBranch";
    public static final String CONTEXT_KEY = GitToolContext.class.getName();
    final AccountToolContext account;
    @Getter(AccessLevel.PACKAGE)
    @Accessors(fluent = true)
    private final String sessionId;
    private final String branchName;
    private GitRepositorySnapshot base;

    public GitToolContext(AccountToolContext account, String sessionId, GitRepositoryBranch branch) {
        this.account = account;
        this.sessionId = sessionId;
        this.branchName = branch == null ? DEFAULT_BRANCH : branch.branchName();
    }

    public static GitToolContext from(ToolContext context) {
        if (context != null && context.getContext().get(CONTEXT_KEY) instanceof GitToolContext gitToolContext
                && gitToolContext.account.equals(context.getContext().get(AccountToolContext.TOOL_CONTEXT_KEY))
                && gitToolContext.sessionId.equals(context.getContext().get(AgentTool.SESSION_ID))
                && !gitToolContext.sessionId.isBlank()) {
            return gitToolContext;
        }
        throw new GitRepositoryException("MISSING_TOOL_CONTEXT", "请从聊天轮次调用该工具。");
    }

    UUID userId() { return account.userId(); }

    /** 一轮内固定远端版本。恢复草稿或提交成功时使用指定版本，不再查询分支 HEAD。 */
    synchronized GitRepositorySnapshot base(GiteaClient gitea, String commitSha) {
        if (base == null || commitSha != null && !commitSha.equals(base.baseCommitSha)) {
            GiteaClient client = gitea.forAccount(account, account.repositoryName());
            GitRepositoryBranch target = new GitRepositoryBranch(account.repositoryName(), branchName.strip());
            base = new GitRepositorySnapshot(client, target, commitSha == null ? client.head(target) : commitSha);
        }
        return base;
    }

    synchronized void refresh() {
        base = null;
    }
}
