package com.dataagent.persistence.service;

import com.baomidou.mybatisplus.extension.toolkit.ChainWrappers;
import com.dataagent.model.git.GitRepositoryBranch;
import com.dataagent.persistence.entity.ChatSessionEntity;
import com.dataagent.persistence.mapper.ChatSessionMapper;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 会话表操作，跨表事务由 PostgresConversationStore 统一控制。 */
@Service
@RequiredArgsConstructor
public class ChatSessionPersistenceService {
    private static final String TOUCH_TIMESTAMP = "updated_at = CURRENT_TIMESTAMP";
    private static final String RECENT_LIMIT = "LIMIT 50";
    private static final String FOR_UPDATE = "FOR UPDATE";

    private final ChatSessionMapper mapper;

    public boolean createIfAbsent(UUID userId, String sessionId, String title) {
        return mapper.createIfAbsent(userId, sessionId, title) == 1;
    }

    public boolean bindOds(UUID userId, String sessionId, UUID id, long scopeVersion) {
        return ChainWrappers.lambdaUpdateChain(mapper)
                .eq(ChatSessionEntity::getUserId, userId)
                .eq(ChatSessionEntity::getSessionId, sessionId)
                .isNull(ChatSessionEntity::getOdsSourceId)
                .set(ChatSessionEntity::getOdsSourceId, id)
                .set(ChatSessionEntity::getOdsScopeVersion, scopeVersion)
                .update();
    }

    public boolean bindGit(UUID userId, String sessionId, GitRepositoryBranch selection) {
        return ChainWrappers.lambdaUpdateChain(mapper)
                .eq(ChatSessionEntity::getUserId, userId)
                .eq(ChatSessionEntity::getSessionId, sessionId)
                .isNull(ChatSessionEntity::getGitBranch)
                .set(ChatSessionEntity::getGitRepository, selection.repositoryName())
                .set(ChatSessionEntity::getGitBranch, selection.branchName())
                .update();
    }

    public boolean lock(UUID userId, String sessionId) {
        return lockAndGet(userId, sessionId) != null;
    }

    public ChatSessionEntity lockAndGet(UUID userId, String sessionId) {
        return ChainWrappers.lambdaQueryChain(mapper)
                .eq(ChatSessionEntity::getUserId, userId)
                .eq(ChatSessionEntity::getSessionId, sessionId)
                .last(FOR_UPDATE)
                .one();
    }

    public ChatSessionEntity find(UUID userId, String sessionId) {
        return ChainWrappers.lambdaQueryChain(mapper)
                .eq(ChatSessionEntity::getUserId, userId)
                .eq(ChatSessionEntity::getSessionId, sessionId)
                .one();
    }

    public Map<String, String> titlesBySessionIds(UUID userId, Collection<String> sessionIds) {
        if (sessionIds.isEmpty()) return Map.of();
        return ChainWrappers.lambdaQueryChain(mapper)
                .select(ChatSessionEntity::getSessionId, ChatSessionEntity::getTitle)
                .eq(ChatSessionEntity::getUserId, userId)
                .in(ChatSessionEntity::getSessionId, sessionIds)
                .list()
                .stream()
                .collect(Collectors.toMap(ChatSessionEntity::getSessionId, ChatSessionEntity::getTitle));
    }

    public void delete(UUID userId, String sessionId) {
        ChainWrappers.lambdaUpdateChain(mapper)
                .eq(ChatSessionEntity::getUserId, userId)
                .eq(ChatSessionEntity::getSessionId, sessionId)
                .remove();
    }

    public boolean rename(UUID userId, String sessionId, String title) {
        return ChainWrappers.lambdaUpdateChain(mapper)
                .eq(ChatSessionEntity::getUserId, userId)
                .eq(ChatSessionEntity::getSessionId, sessionId)
                .set(ChatSessionEntity::getTitle, title)
                .update();
    }

    public void touch(UUID userId, String sessionId) {
        ChainWrappers.lambdaUpdateChain(mapper)
                .eq(ChatSessionEntity::getUserId, userId)
                .eq(ChatSessionEntity::getSessionId, sessionId)
                .setSql(TOUCH_TIMESTAMP)
                .update();
    }

    public List<ChatSessionEntity> recent(UUID userId) {
        return ChainWrappers.lambdaQueryChain(mapper)
                .eq(ChatSessionEntity::getUserId, userId)
                .orderByDesc(ChatSessionEntity::getUpdatedAt)
                .orderByAsc(ChatSessionEntity::getSessionId)
                .last(RECENT_LIMIT)
                .list();
    }
}
