package com.dataagent.persistence.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.dataagent.persistence.entity.OdsDataSourceEntity;
import com.dataagent.persistence.mapper.OdsDataSourceMapper;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class OdsDataSourcePersistenceService {
    private final OdsDataSourceMapper mapper;

    public List<OdsDataSourceEntity> listOwned(UUID userId) {
        return mapper.selectList(Wrappers.<OdsDataSourceEntity>lambdaQuery()
                .eq(OdsDataSourceEntity::getUserId, userId).orderByAsc(OdsDataSourceEntity::getName));
    }

    public OdsDataSourceEntity findOwned(UUID userId, UUID id) {
        return mapper.selectOne(Wrappers.<OdsDataSourceEntity>lambdaQuery()
                .eq(OdsDataSourceEntity::getUserId, userId).eq(OdsDataSourceEntity::getId, id));
    }

    public void insertOwned(OdsDataSourceEntity row) {
        mapper.insert(row);
    }

    public boolean updateOwned(OdsDataSourceEntity row, long expectedVersion) {
        return mapper.updateOwned(row, expectedVersion) == 1;
    }

    public boolean deleteOwned(UUID userId, UUID id, long expectedVersion) {
        return mapper.deleteOwned(userId, id, expectedVersion) == 1;
    }
}
