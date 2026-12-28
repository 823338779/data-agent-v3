package com.dataagent.tool.git;

import com.dataagent.model.account.AccountToolContext;
import com.dataagent.model.git.GitChangeSetRepository;
import com.dataagent.model.git.GitRepositoryBranch;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class GitRepositoryFactory {
    private final GiteaClient giteaClient;
    private final GitChangeSetRepository changeSetRepository;

    GitRepository create(AccountToolContext account, String sessionId, GitRepositoryBranch boundBranch) {
        return new GitRepository(giteaClient, account,
                () -> changeSetRepository.find(account.userId(), sessionId).orElse(null), boundBranch);
    }
}
