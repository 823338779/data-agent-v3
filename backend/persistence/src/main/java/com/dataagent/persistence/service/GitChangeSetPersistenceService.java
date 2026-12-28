package com.dataagent.persistence.service;

import com.baomidou.mybatisplus.extension.toolkit.ChainWrappers;
import com.dataagent.persistence.entity.GitChangeSetEntity;
import com.dataagent.persistence.mapper.GitChangeSetMapper;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 按账号和会话读写代码修改集主表。 */
@Service("gitChangeSetPersistenceService")
@RequiredArgsConstructor
public class GitChangeSetPersistenceService {
    private final GitChangeSetMapper mapper;

    public GitChangeSetEntity find(UUID userId, String sessionId) {
        return ChainWrappers.lambdaQueryChain(mapper)
                .eq(GitChangeSetEntity::getUserId, userId)
                .eq(GitChangeSetEntity::getSessionId, sessionId)
                .one();
    }

    public List<GitChangeSetEntity> pendingForUser(UUID userId) {
        return ChainWrappers.lambdaQueryChain(mapper)
                .eq(GitChangeSetEntity::getUserId, userId)
                .in(GitChangeSetEntity::getStatus, "DRAFT", "SUBMITTING")
                .list();
    }

    public void saveChangeSet(GitChangeSetEntity entity) {
        mapper.saveChangeSet(entity);
    }

    public void deleteForSession(UUID userId, String sessionId) {
        ChainWrappers.lambdaUpdateChain(mapper)
                .eq(GitChangeSetEntity::getUserId, userId)
                .eq(GitChangeSetEntity::getSessionId, sessionId)
                .remove();
    }

    public void deleteDraft(UUID userId, String sessionId) {
        ChainWrappers.lambdaUpdateChain(mapper)
                .eq(GitChangeSetEntity::getUserId, userId)
                .eq(GitChangeSetEntity::getSessionId, sessionId)
                .eq(GitChangeSetEntity::getStatus, "DRAFT")
                .remove();
    }

    public boolean hasSubmitting(UUID userId, String sessionId) {
        return ChainWrappers.lambdaQueryChain(mapper)
                .eq(GitChangeSetEntity::getUserId, userId)
                .eq(GitChangeSetEntity::getSessionId, sessionId)
                .eq(GitChangeSetEntity::getStatus, "SUBMITTING")
                .exists();
    }
}
