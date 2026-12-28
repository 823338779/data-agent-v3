package com.dataagent.tool.git;

import com.dataagent.model.git.GitBranchesResponse;
import com.dataagent.model.git.GitCreateBranchRequest;
import com.dataagent.model.git.GitRepositoryBranch;
import com.dataagent.model.git.GitRepositoryException;
import com.dataagent.model.git.GitChangeSetStatus;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.function.Supplier;
import com.dataagent.model.git.GitChangeSet;
import com.dataagent.model.account.AccountToolContext;

/** 首次读取时固定会话绑定分支的远端提交，随后只浏览该提交的树和普通文件。 */
public final class GitRepository {
    private final GiteaClient giteaClient;
    private final Supplier<GitChangeSet> changeSetSupplier;
    private final AccountToolContext account;
    private final GitRepositoryBranch boundBranch;
    private GitRepositorySnapshot snapshot;

    public GitRepository(GiteaClient giteaClient, AccountToolContext account, Supplier<GitChangeSet> changeSetSupplier) {
        this(giteaClient, account, changeSetSupplier, null);
    }

    public GitRepository(GiteaClient giteaClient, AccountToolContext account, Supplier<GitChangeSet> changeSetSupplier,
            GitRepositoryBranch boundBranch) {
        this.giteaClient = giteaClient.forToken(account.giteaToken() == null ? "" : account.giteaToken());
        this.account = account;
        this.changeSetSupplier = changeSetSupplier;
        this.boundBranch = boundBranch;
    }

    UUID userId() { return account.userId(); }

    GiteaClient client() {
        if (account.repositoryName() == null || account.repositoryName().isBlank()) {
            throw new GitRepositoryException("REPOSITORY_NOT_CONFIGURED", "请先在账号设置中配置 metric_store 仓库和 Gitea token。");
        }
        if (account.credentialErrorMessage() != null) throw new GitRepositoryException("CREDENTIAL_STORAGE_UNAVAILABLE", account.credentialErrorMessage());
        if (account.giteaToken() == null || account.giteaToken().isBlank()) {
            throw new GitRepositoryException("REPOSITORY_NOT_CONFIGURED", "请先在账号设置中配置 Gitea token。");
        }
        if (!GiteaClient.validToken(account.giteaToken())) {
            throw new GitRepositoryException("INVALID_TOKEN", "Gitea token 格式无效，请在账号设置中重新配置。");
        }
        return giteaClient;
    }

    void requireRepository(String repositoryName) {
        client();
        if (!account.repositoryName().equals(giteaClient.repositoryName(repositoryName))) {
            throw new GitRepositoryException("REPOSITORY_MISMATCH", "仓库与当前账号绑定的仓库不一致，请核对账号设置。");
        }
    }

    public GitBranchesResponse branches(int page) { return client().branches(account.repositoryName(), page); }

    public GitRepositoryBranch createBranch(GitCreateBranchRequest request) {
        requireRepository(request.repositoryName());
        return giteaClient.createBranch(account.repositoryName(), request.baseBranch(), request.branchName());
    }

    synchronized GitRepositorySnapshot snapshot() {
        client();
        GitRepositoryBranch target = new GitRepositoryBranch(
                giteaClient.repositoryName(boundBranch.repositoryName()), boundBranch.branchName().strip());
        GitChangeSet draft = changeSetSupplier.get();
        if (draft != null && draft.getStatus() != GitChangeSetStatus.COMMITTED) {
            return new GitRepositorySnapshot(giteaClient, target, draft.getBaseCommitSha(), draft.getFileChangesByPath());
        }
        if (snapshot == null) {
            snapshot = new GitRepositorySnapshot(giteaClient, target, giteaClient.head(target));
        }
        return snapshot;
    }

    synchronized void useCommit(String commitSha) {
        snapshot = new GitRepositorySnapshot(giteaClient, boundBranch, commitSha);
    }

    synchronized void refresh() {
        snapshot = null;
    }

    static String scope(String path) {
        if (path == null || path.isEmpty() || ".".equals(path)) return "";
        if (!validPath(path)) throw new GitRepositoryException("INVALID_PATH", "请使用仓库相对路径");
        return path;
    }

    static boolean validPath(String path) {
        if (path.isEmpty() || path.indexOf('\\') >= 0 || path.indexOf('\0') >= 0
                || path.matches("(?s)^[A-Za-z]:.*") || path.getBytes(StandardCharsets.UTF_8).length > 4096) return false;
        for (String part : path.split("/", -1)) {
            if (part.isEmpty() || ".".equals(part) || "..".equals(part)) return false;
        }
        return true;
    }

    static GitRepositoryException unavailable() { return new GitRepositoryException("REPOSITORY_UNAVAILABLE", "无法读取 Gitea 文件内容"); }

    static GitRepositoryException invalid(String message) { return new GitRepositoryException("INVALID_ARGUMENT", message); }
}
