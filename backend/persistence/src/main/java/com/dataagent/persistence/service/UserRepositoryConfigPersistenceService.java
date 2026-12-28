package com.dataagent.persistence.service;

import com.baomidou.mybatisplus.extension.toolkit.ChainWrappers;
import com.dataagent.persistence.entity.UserRepositoryConfigEntity;
import com.dataagent.persistence.mapper.UserRepositoryConfigMapper;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 账号仓库与凭据配置的读写及乐观版本递增。 */
@Service
@RequiredArgsConstructor
public class UserRepositoryConfigPersistenceService {
    private static final String BUMP_VERSION = "config_version = config_version + 1";
    private final UserRepositoryConfigMapper mapper;

    public void create(UUID userId) {
        UserRepositoryConfigEntity configuration = new UserRepositoryConfigEntity();
        configuration.setUserId(userId);
        mapper.insert(configuration);
    }

    public void save(UserRepositoryConfigEntity configuration) {
        mapper.insert(configuration);
    }

    public UserRepositoryConfigEntity findByUserId(UUID userId) {
        return mapper.selectById(userId);
    }

    public void deleteByUserId(UUID userId) {
        mapper.deleteById(userId);
    }

    public void updatePlatformToken(UUID userId, String platformTokenCiphertext) {
        ChainWrappers.lambdaUpdateChain(mapper)
                .eq(UserRepositoryConfigEntity::getUserId, userId)
                .set(UserRepositoryConfigEntity::getPlatformTokenCiphertext, platformTokenCiphertext)
                .setSql(BUMP_VERSION)
                .update();
    }

    public boolean updateConfiguration(UUID userId, String repositoryName, String giteaTokenCiphertext, long expectedConfigVersion) {
        return ChainWrappers.lambdaUpdateChain(mapper)
                .eq(UserRepositoryConfigEntity::getUserId, userId)
                .eq(UserRepositoryConfigEntity::getConfigVersion, expectedConfigVersion)
                .set(UserRepositoryConfigEntity::getMetricStoreRepository, repositoryName)
                .set(UserRepositoryConfigEntity::getGiteaTokenCiphertext, giteaTokenCiphertext)
                .setSql(BUMP_VERSION)
                .update();
    }
}
