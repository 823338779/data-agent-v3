package com.dataagent.app.workflow;

import com.dataagent.model.git.GitChangeSet;
import com.dataagent.model.git.GitChangeSetRepository;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

public final class InMemoryGitChangeSetRepository implements GitChangeSetRepository {
    private final Map<String, GitChangeSet> byKey = new HashMap<>();

    @Override
    public Optional<GitChangeSet> find(UUID userId, String sessionId) {
        return Optional.ofNullable(byKey.get(key(userId, sessionId)));
    }

    @Override
    public void save(UUID userId, GitChangeSet changeSet) {
        byKey.put(key(userId, changeSet.getSessionId()), changeSet);
    }

    @Override
    public void delete(UUID userId, String sessionId) {
        byKey.remove(key(userId, sessionId));
    }

    private static String key(UUID userId, String sessionId) {
        return userId + ":" + sessionId;
    }
}
