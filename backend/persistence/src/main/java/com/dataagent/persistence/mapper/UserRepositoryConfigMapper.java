package com.dataagent.persistence.mapper;

import java.util.List;
import java.util.UUID;

import com.dataagent.persistence.entity.UserRepositoryConfigEntity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface UserRepositoryConfigMapper {
    record Blocker(String sessionId, String title, String repository, String status) { }

    @Insert("INSERT INTO user_repository_config(user_id) VALUES(#{userId})")
    int insert(UserRepositoryConfigEntity configuration);

    @Select("SELECT * FROM user_repository_config WHERE user_id=#{userId} AND NOT is_deleted")
    UserRepositoryConfigEntity selectById(@Param("userId") UUID userId);

    @Update("""
            UPDATE user_repository_config SET platform_token_ciphertext = #{ciphertext},
                config_version = config_version + 1, updated_at = CURRENT_TIMESTAMP
            WHERE user_id = #{userId} AND NOT is_deleted
            """)
    void updatePlatformToken(@Param("userId") UUID userId, @Param("ciphertext") String ciphertext);

    @Update("""
            UPDATE user_repository_config SET metric_store_repository=#{repository}, gitea_token_ciphertext=#{ciphertext},
                config_version=config_version+1, updated_at=CURRENT_TIMESTAMP
            WHERE user_id=#{userId} AND config_version=#{expectedVersion} AND NOT is_deleted
            """)
    void updateConfiguration(@Param("userId") UUID userId, @Param("repository") String repository,
            @Param("ciphertext") String ciphertext, @Param("expectedVersion") long expectedVersion);

    @Select("""
            SELECT session_id, title, NULL AS repository, status
            FROM chat_run JOIN chat_session USING (user_id, session_id)
            WHERE user_id = #{userId} AND status = 'RUNNING' AND NOT chat_run.is_deleted AND NOT chat_session.is_deleted
            UNION ALL
            SELECT session_id, title, repository, status
            FROM git_change_set JOIN chat_session USING (user_id, session_id)
            WHERE user_id = #{userId} AND status IN ('DRAFT', 'SUBMITTING') AND NOT git_change_set.is_deleted AND NOT chat_session.is_deleted
            ORDER BY session_id, status
            """)
    List<Blocker> blockers(@Param("userId") UUID userId);
}
