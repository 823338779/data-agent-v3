package com.dataagent.persistence.service;

import com.baomidou.mybatisplus.extension.toolkit.ChainWrappers;
import com.dataagent.persistence.entity.UserAccountEntity;
import com.dataagent.persistence.mapper.UserAccountMapper;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 账号身份查询、创建与并发入场行锁。 */
@Service
@RequiredArgsConstructor
public class UserAccountPersistenceService {
    private static final String FOR_UPDATE = "FOR UPDATE";
    private final UserAccountMapper mapper;

    public void create(UUID userId, String username, String passwordHash) {
        mapper.insert(new UserAccountEntity(userId, username, passwordHash));
    }

    public UserAccountEntity findById(UUID userId) {
        return mapper.selectById(userId);
    }

    public void deleteById(UUID userId) {
        mapper.deleteById(userId);
    }

    public boolean lock(UUID userId) {
        return ChainWrappers.lambdaQueryChain(mapper)
                .select(UserAccountEntity::getUserId)
                .eq(UserAccountEntity::getUserId, userId)
                .last(FOR_UPDATE)
                .one() != null;
    }

    public Optional<UserAccountEntity> findByUsername(String normalizedUsername) {
        return ChainWrappers.lambdaQueryChain(mapper)
                .eq(UserAccountEntity::getUsername, normalizedUsername)
                .oneOpt();
    }
}
