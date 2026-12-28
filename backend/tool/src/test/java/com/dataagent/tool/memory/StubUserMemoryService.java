package com.dataagent.tool.memory;

import com.dataagent.model.memory.MemoryItem;
import com.dataagent.model.memory.MemorySnapshot;
import com.dataagent.persistence.service.UserMemoryPersistenceService;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

final class StubUserMemoryService extends UserMemoryPersistenceService {
    UUID userId;
    List<String> tags;
    MemorySnapshot stored;
    boolean conflict;

    StubUserMemoryService() {
        super(null);
    }

    @Override
    public List<String> listTags(UUID owner) {
        return stored == null ? List.of() : stored.item().tags();
    }

    @Override
    public List<MemoryItem> search(UUID owner, List<String> requested) {
        userId = owner;
        tags = requested;
        return List.of(stored.item());
    }

    @Override
    public Optional<MemorySnapshot> find(UUID owner, UUID id) {
        userId = owner;
        return Optional.ofNullable(stored).filter(snapshot -> snapshot.item().id().equals(id));
    }

    @Override
    public void insert(UUID owner, MemoryItem item) {
        userId = owner;
        stored = new MemorySnapshot(item, 1);
    }

    @Override
    public boolean replace(UUID owner, MemoryItem item, long version) {
        userId = owner;
        if (conflict || !stored.item().id().equals(item.id()) || stored.version() != version) return false;
        stored = new MemorySnapshot(item, version + 1);
        return true;
    }

    @Override
    public boolean softDelete(UUID owner, UUID id, long version) {
        userId = owner;
        if (conflict || !stored.item().id().equals(id) || stored.version() != version) return false;
        stored = null;
        return true;
    }
}
