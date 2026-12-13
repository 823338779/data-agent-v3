package com.dataagent.tool.memory;

import com.dataagent.model.memory.MemoryItem;
import com.dataagent.model.memory.MemoryReader;
import com.dataagent.model.memory.MemorySnapshot;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

final class StubMemoryReader implements MemoryReader {
    UUID userId;
    List<String> tags;
    MemorySnapshot stored;

    public List<String> listTags(UUID owner) {
        return stored == null ? List.of() : stored.item().tags();
    }

    public List<MemoryItem> search(UUID owner, List<String> requested) {
        userId = owner;
        tags = requested;
        return List.of(stored.item());
    }

    public Optional<MemorySnapshot> find(UUID owner, UUID id) {
        userId = owner;
        return Optional.ofNullable(stored).filter(snapshot -> snapshot.item().id().equals(id));
    }
}
