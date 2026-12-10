package com.dataagent.persistence.service;

import java.util.Optional;
import java.util.UUID;

import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.dataagent.persistence.entity.UserAccountEntity;
import com.dataagent.persistence.mapper.UserAccountMapper;
import org.springframework.stereotype.Service;

/** 账号身份查询、创建与并发入场行锁。 */
@Service
public class UserAccountPersistenceService extends ServiceImpl<UserAccountMapper, UserAccountEntity> {
    private static final String FOR_UPDATE = "FOR UPDATE";

    public void create(UUID userId, String username, String passwordHash) {
        save(new UserAccountEntity(userId, username, passwordHash));
    }

    public boolean lock(UUID userId) {
        return lambdaQuery()
                .select(UserAccountEntity::getUserId)
                .eq(UserAccountEntity::getUserId, userId)
                .last(FOR_UPDATE)
                .one() != null;
    }

    public Optional<UserAccountEntity> findByUsername(String normalizedUsername) {
        return lambdaQuery().eq(UserAccountEntity::getUsername, normalizedUsername).oneOpt();
    }
}
