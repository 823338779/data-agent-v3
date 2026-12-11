package com.dataagent.tool.git;

import com.dataagent.model.git.GitChangeSet;
import com.dataagent.model.git.GitChangeSetRepository;
import java.util.Optional;
import java.util.UUID;

final class DiffGitChangeSetRepository implements GitChangeSetRepository {
    private final GitChangeSet draft;

    DiffGitChangeSetRepository(GitChangeSet draft) { this.draft = draft; }

    public Optional<GitChangeSet> find(UUID userId, String sessionId) { return Optional.of(draft); }
    public void save(UUID userId, GitChangeSet changeSet) { throw new AssertionError("diff must not save"); }
    public void delete(UUID userId, String sessionId) { throw new AssertionError("diff must not delete"); }
}
