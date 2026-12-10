package com.dataagent.persistence.service;

import java.util.UUID;

import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.dataagent.persistence.entity.UserRepositoryConfigEntity;
import com.dataagent.persistence.mapper.UserRepositoryConfigMapper;
import org.springframework.stereotype.Service;

/** 账号仓库与凭据配置的读写及乐观版本递增。 */
@Service
public class UserRepositoryConfigPersistenceService extends ServiceImpl<UserRepositoryConfigMapper, UserRepositoryConfigEntity> {
    private static final String BUMP_VERSION = "config_version = config_version + 1, updated_at = CURRENT_TIMESTAMP";

    public void create(UUID userId) {
        UserRepositoryConfigEntity configuration = new UserRepositoryConfigEntity();
        configuration.setUserId(userId);
        save(configuration);
    }

    public void updatePlatformToken(UUID userId, String ciphertext) {
        lambdaUpdate().eq(UserRepositoryConfigEntity::getUserId, userId)
                .set(UserRepositoryConfigEntity::getPlatformTokenCiphertext, ciphertext)
                .setSql(BUMP_VERSION)
                .update();
    }

    public boolean updateConfiguration(UUID userId, String repository, String ciphertext, long expectedVersion) {
        return lambdaUpdate().eq(UserRepositoryConfigEntity::getUserId, userId)
                .eq(UserRepositoryConfigEntity::getConfigVersion, expectedVersion)
                .set(UserRepositoryConfigEntity::getMetricStoreRepository, repository)
                .set(UserRepositoryConfigEntity::getGiteaTokenCiphertext, ciphertext)
                .setSql(BUMP_VERSION)
                .update();
    }
}
