package com.dataagent.persistence.service;

import java.util.List;
import java.util.UUID;

import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.dataagent.persistence.entity.GitChangeSetEntity;
import com.dataagent.persistence.mapper.GitChangeSetMapper;
import org.springframework.stereotype.Service;

/** 按账号和会话读写代码修改集主表。 */
@Service("gitChangeSetPersistenceService")
public class GitChangeSetPersistenceService extends ServiceImpl<GitChangeSetMapper, GitChangeSetEntity> {
    public GitChangeSetEntity find(UUID userId, String sessionId) {
        return lambdaQuery()
                .eq(GitChangeSetEntity::getUserId, userId)
                .eq(GitChangeSetEntity::getSessionId, sessionId)
                .one();
    }

    public List<GitChangeSetEntity> pendingForUser(UUID userId) {
        return lambdaQuery()
                .eq(GitChangeSetEntity::getUserId, userId)
                .in(GitChangeSetEntity::getStatus, "DRAFT", "SUBMITTING")
                .list();
    }

    public void saveChangeSet(GitChangeSetEntity entity) {
        getBaseMapper().saveChangeSet(entity);
    }

    public void deleteForSession(UUID userId, String sessionId) {
        lambdaUpdate()
                .eq(GitChangeSetEntity::getUserId, userId)
                .eq(GitChangeSetEntity::getSessionId, sessionId)
                .remove();
    }

    public void deleteDraft(UUID userId, String sessionId) {
        lambdaUpdate()
                .eq(GitChangeSetEntity::getUserId, userId)
                .eq(GitChangeSetEntity::getSessionId, sessionId)
                .eq(GitChangeSetEntity::getStatus, "DRAFT")
                .remove();
    }

    public boolean hasSubmitting(UUID userId, String sessionId) {
        return lambdaQuery()
                .eq(GitChangeSetEntity::getUserId, userId)
                .eq(GitChangeSetEntity::getSessionId, sessionId)
                .eq(GitChangeSetEntity::getStatus, "SUBMITTING")
                .exists();
    }
}
