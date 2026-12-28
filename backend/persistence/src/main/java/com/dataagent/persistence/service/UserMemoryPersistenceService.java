package com.dataagent.persistence.service;

import com.alibaba.fastjson2.JSON;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.toolkit.ChainWrappers;
import com.dataagent.model.memory.MemoryItem;
import com.dataagent.model.memory.MemorySnapshot;
import com.dataagent.persistence.entity.UserMemoryEntity;
import com.dataagent.persistence.mapper.UserMemoryMapper;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 用户跨会话长期记忆持久化服务，所有操作按账号隔离与乐观锁版本控制。 */
@Service
@RequiredArgsConstructor
public class UserMemoryPersistenceService {
    private static final String BUMP_VERSION = "version = version + 1";
    private final UserMemoryMapper mapper;

    public List<String> listTags(UUID userId) {
        return mapper.listTags(userId);
    }

    public List<MemoryItem> search(UUID userId, List<String> tags) {
        return mapper.search(userId, tags).stream().map(UserMemoryPersistenceService::item).toList();
    }

    public Optional<MemorySnapshot> find(UUID userId, UUID id) {
        return ChainWrappers.lambdaQueryChain(mapper)
                .eq(UserMemoryEntity::getUserId, userId)
                .eq(UserMemoryEntity::getId, id)
                .oneOpt()
                .map(row -> new MemorySnapshot(item(row), row.getVersion()));
    }

    public void insert(UUID userId, MemoryItem item) {
        mapper.insert(row(userId, item, 1));
    }

    public boolean replace(UUID userId, MemoryItem item, long version) {
        UserMemoryEntity update = new UserMemoryEntity();
        update.setContent(item.content());
        update.setTagsJson(JSON.toJSONString(item.tags()));
        return mapper.update(update, Wrappers.<UserMemoryEntity>lambdaUpdate()
                .eq(UserMemoryEntity::getUserId, userId)
                .eq(UserMemoryEntity::getId, item.id())
                .eq(UserMemoryEntity::getVersion, version)
                .setSql(BUMP_VERSION)) == 1;
    }

    public boolean softDelete(UUID userId, UUID id, long version) {
        return ChainWrappers.lambdaUpdateChain(mapper)
                .eq(UserMemoryEntity::getUserId, userId)
                .eq(UserMemoryEntity::getId, id)
                .eq(UserMemoryEntity::getVersion, version)
                .set(UserMemoryEntity::getDeleted, true)
                .setSql(BUMP_VERSION)
                .update();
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
