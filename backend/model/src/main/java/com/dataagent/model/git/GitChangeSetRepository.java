package com.dataagent.model.git;

import java.util.Optional;
import java.util.UUID;

public interface GitChangeSetRepository {
    Optional<GitChangeSet> find(UUID userId, String sessionId);
    void save(UUID userId, GitChangeSet changeSet);
    void delete(UUID userId, String sessionId);
}
