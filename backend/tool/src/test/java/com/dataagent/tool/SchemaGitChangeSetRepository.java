package com.dataagent.tool;

import com.dataagent.model.git.GitChangeSet;
import com.dataagent.model.git.GitChangeSetRepository;
import java.util.Optional;
import java.util.UUID;

final class SchemaGitChangeSetRepository implements GitChangeSetRepository {
    public Optional<GitChangeSet> find(UUID userId, String sessionId) { return Optional.empty(); }
    public void save(UUID userId, GitChangeSet changeSet) { throw new AssertionError("schema must not write"); }
    public void delete(UUID userId, String sessionId) { throw new AssertionError("schema must not delete"); }
}
