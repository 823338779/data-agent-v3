package com.dataagent.persistence.service;

import com.alibaba.fastjson2.JSON;
import com.dataagent.model.memory.MemoryItem;
import com.dataagent.model.memory.MemoryReader;
import com.dataagent.model.memory.MemorySnapshot;
import com.dataagent.persistence.entity.UserMemoryEntity;
import com.dataagent.persistence.mapper.UserMemoryMapper;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class UserMemoryService implements MemoryReader {
    private final UserMemoryMapper mapper;

    @Override
    public List<String> listTags(UUID userId) {
        return mapper.listTags(userId);
    }

    @Override
    public List<MemoryItem> search(UUID userId, List<String> tags) {
        return mapper.search(userId, tags).stream().map(UserMemoryService::item).toList();
    }

    @Override
    public Optional<MemorySnapshot> find(UUID userId, UUID id) {
        return Optional.ofNullable(mapper.findOwned(userId, id))
                .map(row -> new MemorySnapshot(item(row), row.getVersion()));
    }

    public void insert(UUID userId, MemoryItem item) {
        mapper.insert(row(userId, item, 1));
    }

    public boolean replace(UUID userId, MemoryItem item, long version) {
        return mapper.replaceOwned(row(userId, item, version)) == 1;
    }

    public boolean softDelete(UUID userId, UUID id, long version) {
        return mapper.softDeleteOwned(userId, id, version) == 1;
    }

    private static MemoryItem item(UserMemoryEntity row) {
        return new MemoryItem(row.getId(), row.getContent(), JSON.parseArray(row.getTagsJson(), String.class));
    }

    private static UserMemoryEntity row(UUID userId, MemoryItem item, long version) {
        UserMemoryEntity row = new UserMemoryEntity();
        row.setUserId(userId);
        row.setId(item.id());
        row.setContent(item.content());
        row.setTagsJson(JSON.toJSONString(item.tags()));
        row.setVersion(version);
        return row;
    }
}
