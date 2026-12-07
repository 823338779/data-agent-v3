package com.dataagent.tool.git;

import com.dataagent.model.account.AccountToolContext;
import com.dataagent.model.git.GitChangeSetRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class GitRepositoryFactory {
    private final GiteaClient gitea;
    private final GitChangeSetRepository changes;

    GitRepository create(AccountToolContext account, String sessionId) {
        return new GitRepository(gitea, account, () -> changes.find(account.userId(), sessionId).orElse(null));
    }
}
