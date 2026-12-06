package com.dataagent.persistence.mapper;

import java.util.List;
import java.util.UUID;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.dataagent.persistence.entity.UserRepositoryConfigEntity;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface UserRepositoryConfigMapper extends BaseMapper<UserRepositoryConfigEntity> {
    record Blocker(String sessionId, String title, String repository, String status) { }

    @Update("""
            UPDATE user_repository_config SET platform_token_ciphertext = #{ciphertext},
                config_version = config_version + 1, updated_at = CURRENT_TIMESTAMP
            WHERE user_id = #{userId}
            """)
    void updatePlatformToken(@Param("userId") UUID userId, @Param("ciphertext") String ciphertext);

    default void updateConfiguration(UUID userId, String repository, String ciphertext, long expectedVersion) {
        update(Wrappers.lambdaUpdate(UserRepositoryConfigEntity.class)
                .eq(UserRepositoryConfigEntity::getUserId, userId)
                .eq(UserRepositoryConfigEntity::getConfigVersion, expectedVersion)
                .set(UserRepositoryConfigEntity::getMetricStoreRepository, repository)
                .set(UserRepositoryConfigEntity::getGiteaTokenCiphertext, ciphertext)
                .setIncrBy(UserRepositoryConfigEntity::getConfigVersion, 1)
                .setSql("updated_at = CURRENT_TIMESTAMP"));
    }

    @Select("""
            SELECT session_id, title, NULL AS repository, status
            FROM chat_run JOIN chat_session USING (user_id, session_id)
            WHERE user_id = #{userId} AND status = 'RUNNING'
            UNION ALL
            SELECT session_id, title, repository, status
            FROM git_change_set JOIN chat_session USING (user_id, session_id)
            WHERE user_id = #{userId} AND status IN ('DRAFT', 'SUBMITTING')
            ORDER BY session_id, status
            """)
    List<Blocker> blockers(@Param("userId") UUID userId);
}
