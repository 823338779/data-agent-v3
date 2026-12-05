package com.metricplatform.runtimeimpl.persistence.mapper;

import java.util.UUID;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.metricplatform.runtimeimpl.persistence.entity.GitChangeSetEntity;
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

    default int updateChangeSet(GitChangeSetEntity row) {
        return update(Wrappers.lambdaUpdate(GitChangeSetEntity.class)
                .eq(GitChangeSetEntity::getUserId, row.getUserId())
                .eq(GitChangeSetEntity::getSessionId, row.getSessionId())
                .set(GitChangeSetEntity::getChangeSetId, row.getChangeSetId())
                .set(GitChangeSetEntity::getRepository, row.getRepository())
                .set(GitChangeSetEntity::getBranch, row.getBranch())
                .set(GitChangeSetEntity::getBaseCommitSha, row.getBaseCommitSha())
                .set(GitChangeSetEntity::getStatus, row.getStatus())
                .set(GitChangeSetEntity::getCommitMessage, row.getCommitMessage())
                .set(GitChangeSetEntity::getCommittedSha, row.getCommittedSha())
                .set(GitChangeSetEntity::getCommitUrl, row.getCommitUrl())
                .setSql("updated_at = CURRENT_TIMESTAMP"));
    }

    private static LambdaQueryWrapper<GitChangeSetEntity> forSession(UUID userId, String sessionId) {
        return Wrappers.lambdaQuery(GitChangeSetEntity.class)
                .eq(GitChangeSetEntity::getUserId, userId)
                .eq(GitChangeSetEntity::getSessionId, sessionId);
    }
}
