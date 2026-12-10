package com.dataagent.tool.git;

import com.dataagent.model.account.AccountToolContext;
import com.dataagent.model.git.GitChangeSetRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class GitRepositoryFactory {
    private final GiteaClient giteaClient;
    private final GitChangeSetRepository changeSetRepository;

    GitRepository create(AccountToolContext account, String sessionId) {
        return new GitRepository(giteaClient, account, () -> changeSetRepository.find(account.userId(), sessionId).orElse(null));
    }
}
