package com.dataagent.tool.git;

import com.dataagent.model.git.GitChangeSet;
import com.dataagent.model.git.GitChangeSetRepository;
import java.util.Optional;
import java.util.UUID;

final class InMemoryGitChangeSetRepository implements GitChangeSetRepository {
    private GitChangeSet current;
    int reads;

    @Override
    public Optional<GitChangeSet> find(UUID userId, String sessionId) {
        reads++;
        return Optional.ofNullable(current);
    }

    @Override
    public void save(UUID userId, GitChangeSet changeSet) {
        current = changeSet;
    }

    @Override
    public void delete(UUID userId, String sessionId) {
        current = null;
    }
}
