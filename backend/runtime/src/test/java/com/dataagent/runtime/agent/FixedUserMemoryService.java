package com.dataagent.runtime.agent;

import com.dataagent.model.memory.MemoryItem;
import com.dataagent.model.memory.MemorySnapshot;
import com.dataagent.persistence.service.UserMemoryService;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

final class FixedUserMemoryService extends UserMemoryService {
    int searchCount;

    FixedUserMemoryService() {
        super(null);
    }

    @Override
    public List<String> listTags(UUID userId) {
        return List.of("偏好");
    }

    @Override
    public List<MemoryItem> search(UUID userId, List<String> tags) {
        searchCount++;
        return List.of();
    }

    @Override
    public Optional<MemorySnapshot> find(UUID userId, UUID id) {
        return Optional.of(new MemorySnapshot(new MemoryItem(id, "旧内容", listTags(userId)), 1));
    }
}
