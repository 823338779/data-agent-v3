package com.dataagent.app.config;

import com.dataagent.model.memory.MemoryItem;
import com.dataagent.model.memory.MemorySnapshot;
import com.dataagent.persistence.service.UserMemoryPersistenceService;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

final class CatalogUserMemoryService extends UserMemoryPersistenceService {
    final Map<UUID, List<String>> catalogs = new ConcurrentHashMap<>();
    final AtomicInteger catalogCalls = new AtomicInteger();

    CatalogUserMemoryService() {
        super(null);
    }

    @Override
    public List<String> listTags(UUID userId) {
        catalogCalls.incrementAndGet();
        if (!catalogs.containsKey(userId)) throw new IllegalStateException("目录加载失败");
        return catalogs.get(userId);
    }

    @Override
    public List<MemoryItem> search(UUID userId, List<String> tags) {
        return List.of(new MemoryItem(UUID.randomUUID(), "正文-" + userId, tags));
    }

    @Override
    public Optional<MemorySnapshot> find(UUID userId, UUID id) {
        throw new AssertionError("不应读取单条记忆");
    }
}
