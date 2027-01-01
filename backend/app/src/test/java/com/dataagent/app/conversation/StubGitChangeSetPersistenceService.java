package com.dataagent.app.conversation;

import com.dataagent.persistence.service.GitChangeSetPersistenceService;

import java.util.UUID;

class StubGitChangeSetPersistenceService extends GitChangeSetPersistenceService {
    StubGitChangeSetPersistenceService() {
        super(null);
    }

    @Override
    public boolean hasSubmitting(UUID userId, String sessionId) {
        return false;
    }
}
