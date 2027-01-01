package com.dataagent.app.conversation;

import com.dataagent.persistence.service.UserAccountPersistenceService;

import java.util.UUID;

class StubUserAccountPersistenceService extends UserAccountPersistenceService {
    StubUserAccountPersistenceService() {
        super(null);
    }

    @Override
    public boolean lock(UUID userId) {
        return true;
    }
}
