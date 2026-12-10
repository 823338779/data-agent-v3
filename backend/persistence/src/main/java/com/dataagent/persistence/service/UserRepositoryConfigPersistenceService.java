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

    public void updatePlatformToken(UUID userId, String giteaTokenCiphertext) {
        lambdaUpdate().eq(UserRepositoryConfigEntity::getUserId, userId)
                .set(UserRepositoryConfigEntity::getPlatformTokenCiphertext, giteaTokenCiphertext)
                .setSql(BUMP_VERSION)
                .update();
    }

    public boolean updateConfiguration(UUID userId, String repositoryName, String giteaTokenCiphertext, long expectedConfigVersion) {
        return lambdaUpdate().eq(UserRepositoryConfigEntity::getUserId, userId)
                .eq(UserRepositoryConfigEntity::getConfigVersion, expectedConfigVersion)
                .set(UserRepositoryConfigEntity::getMetricStoreRepository, repositoryName)
                .set(UserRepositoryConfigEntity::getGiteaTokenCiphertext, giteaTokenCiphertext)
                .setSql(BUMP_VERSION)
                .update();
    }
}
