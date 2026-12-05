package com.metricplatform.runtimeimpl.persistence.mapper;

import java.util.UUID;
import com.metricplatform.runtimeimpl.persistence.entity.GitChangeSetEntity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Delete;

@Mapper
public interface GitChangeSetMapper {
    @Select("SELECT * FROM git_change_set WHERE user_id = #{userId} AND session_id = #{sessionId}")
    GitChangeSetEntity find(@Param("userId") UUID userId, @Param("sessionId") String sessionId);

    @Delete("DELETE FROM git_change_set WHERE user_id = #{userId} AND session_id = #{sessionId}")
    void delete(@Param("userId") UUID userId, @Param("sessionId") String sessionId);

    @Insert("""
            INSERT INTO git_change_set (user_id, session_id, change_set_id, repository, branch, base_commit_sha,
                status, commit_message, committed_sha, commit_url)
            VALUES (#{userId}, #{sessionId}, #{changeSetId}, #{repository}, #{branch}, #{baseCommitSha},
                #{status}, #{commitMessage}, #{committedSha}, #{commitUrl})
            ON CONFLICT (session_id) DO UPDATE SET change_set_id = EXCLUDED.change_set_id,
                repository = EXCLUDED.repository, branch = EXCLUDED.branch, base_commit_sha = EXCLUDED.base_commit_sha,
                status = EXCLUDED.status, commit_message = EXCLUDED.commit_message,
                committed_sha = EXCLUDED.committed_sha, commit_url = EXCLUDED.commit_url, updated_at = CURRENT_TIMESTAMP
            WHERE git_change_set.user_id = EXCLUDED.user_id
            """)
    int save(GitChangeSetEntity entity);
}
