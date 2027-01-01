package com.dataagent.app.conversation;

import com.dataagent.persistence.service.ChatRunPersistenceService;

import java.util.UUID;

class StubChatRunPersistenceService extends ChatRunPersistenceService {
    StubChatRunPersistenceService() {
        super(null);
    }

    @Override
    public boolean hasActive(UUID userId, String sessionId) {
        return false;
    }
}
