package com.dataagent.app.conversation;

import com.dataagent.app.account.AccountService;
import com.dataagent.app.ods.OdsBindingService;
import com.dataagent.model.account.AccountException;
import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.account.AccountToolContext;
import com.dataagent.model.agent.RunContext;
import com.dataagent.model.api.ChatRequest;
import com.dataagent.model.git.GitRepositoryBranch;
import com.dataagent.model.ods.OdsBinding;
import com.dataagent.persistence.entity.ChatSessionEntity;
import com.dataagent.persistence.service.ChatSessionPersistenceService;
import com.dataagent.tool.git.helpers.GitToolContext;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** 在受理事务内，根据已锁定的会话和本次请求确定工具可访问的资源。 */
@Component
@RequiredArgsConstructor
class RunContextFactory {
    private final AccountService accounts;
    private final ChatSessionPersistenceService sessions;
    private final OdsBindingService odsBindings;

    RunContext create(AccountIdentity identity, ChatSessionEntity session, ChatRequest request, boolean answering) {
        String sessionId = session.getSessionId();
        AccountToolContext account = accounts.toolContext(identity.userId());
        OdsBinding ods = odsBindings.bind(session, request.getOdsSelection(), answering);
        GitRepositoryBranch branch = bindGit(session, request.getGitBranch(), account.repositoryName());

        Map<String, Object> toolContext = new HashMap<>();
        toolContext.put(AccountToolContext.TOOL_CONTEXT_KEY, account);
        toolContext.put(GitToolContext.CONTEXT_KEY, new GitToolContext(account, sessionId, branch));
        if (branch != null) {
            toolContext.put(GitToolContext.SELECTION, branch);
        }
        if (ods != null) {
            toolContext.put(OdsBinding.CONTEXT_KEY, ods);
        }
        return new RunContext(identity, sessionId, UUID.randomUUID().toString(), toolContext);
    }

    private GitRepositoryBranch bindGit(ChatSessionEntity session, GitRepositoryBranch requested, String repositoryName) {
        GitRepositoryBranch bound = session.gitSelection();
        if (requested != null && !requested.repositoryName().equals(repositoryName)) {
            throw new AccountException(409, "REPOSITORY_MISMATCH", "请求的仓库与账号设置不一致，请核对仓库。");
        }
        if (bound != null) {
            if (requested != null && !bound.equals(requested)) {
                throw new AccountException(409, "GIT_BRANCH_CONFLICT", "当前会话已绑定分支 " + bound.branchName() + "，切换分支请新建对话。");
            }
            if (!bound.repositoryName().equals(repositoryName)) {
                throw new AccountException(409, "REPOSITORY_MISMATCH", "当前会话绑定的仓库与账号设置不一致，请新建对话。");
            }
            return bound;
        }
        GitRepositoryBranch choice = requested;
        if (choice == null) {
            if (repositoryName == null || repositoryName.isBlank()) return null;
            choice = new GitRepositoryBranch(repositoryName, GitToolContext.DEFAULT_BRANCH);
        }
        if (!sessions.bindGit(session.getUserId(), session.getSessionId(), choice)) {
            throw new AccountException(409, "GIT_BRANCH_CONFLICT", "当前会话分支状态已变化，请刷新后重试。");
        }
        return choice;
    }
}
