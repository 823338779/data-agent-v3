package com.dataagent.persistence.mapper;

import java.util.UUID;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.dataagent.persistence.entity.GitChangeSetEntity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface GitChangeSetMapper extends BaseMapper<GitChangeSetEntity> {
    default GitChangeSetEntity find(UUID userId, String sessionId) {
        return selectOne(forSession(userId, sessionId));
    }

    default void deleteForSession(UUID userId, String sessionId) {
        delete(forSession(userId, sessionId));
    }

    default void deleteDraft(UUID userId, String sessionId) {
        delete(forSession(userId, sessionId).eq(GitChangeSetEntity::getStatus, "DRAFT"));
    }

    @Insert("""
            INSERT INTO git_change_set(user_id, session_id, change_set_id, repository, branch, base_commit_sha,
                status, commit_message, committed_sha, commit_url)
            VALUES(#{userId}, #{sessionId}, #{changeSetId}, #{repository}, #{branch}, #{baseCommitSha},
                #{status}, #{commitMessage}, #{committedSha}, #{commitUrl})
            ON CONFLICT (session_id) DO UPDATE SET change_set_id=EXCLUDED.change_set_id, repository=EXCLUDED.repository,
                branch=EXCLUDED.branch, base_commit_sha=EXCLUDED.base_commit_sha, status=EXCLUDED.status,
                commit_message=EXCLUDED.commit_message, committed_sha=EXCLUDED.committed_sha, commit_url=EXCLUDED.commit_url,
                created_at=CASE WHEN git_change_set.is_deleted THEN EXCLUDED.created_at ELSE git_change_set.created_at END,
                is_deleted=false
            WHERE git_change_set.user_id=EXCLUDED.user_id
            """)
    void saveChangeSet(GitChangeSetEntity row);

    private static LambdaQueryWrapper<GitChangeSetEntity> forSession(UUID userId, String sessionId) {
        return Wrappers.lambdaQuery(GitChangeSetEntity.class)
                .eq(GitChangeSetEntity::getUserId, userId)
                .eq(GitChangeSetEntity::getSessionId, sessionId);
    }
}
