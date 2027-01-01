package com.dataagent.app.conversation;

import com.dataagent.persistence.service.ChatSessionPersistenceService;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

class StubChatSessionPersistenceService extends ChatSessionPersistenceService {
    final List<String> deletedSessions = new ArrayList<>();

    StubChatSessionPersistenceService() {
        super(null);
    }

    @Override
    public boolean lock(UUID userId, String sessionId) {
        return true;
    }

    @Override
    public void delete(UUID userId, String sessionId) {
        deletedSessions.add(userId + ":" + sessionId);
    }
}
