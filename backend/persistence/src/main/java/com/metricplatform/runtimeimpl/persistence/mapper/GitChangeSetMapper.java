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
            MERGE INTO git_change_set (user_id, session_id, change_set_id, repository, branch, base_commit_sha,
                status, commit_message, committed_sha, commit_url, updated_at)
            KEY (session_id)
            SELECT user_id, session_id, #{changeSetId}, #{repository}, #{branch}, #{baseCommitSha},
                #{status}, #{commitMessage}, #{committedSha}, #{commitUrl}, CURRENT_TIMESTAMP
            FROM chat_session WHERE user_id = #{userId} AND session_id = #{sessionId}
            """)
    int save(GitChangeSetEntity entity);
}
