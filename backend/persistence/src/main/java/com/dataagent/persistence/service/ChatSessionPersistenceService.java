package com.dataagent.persistence.service;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.dataagent.persistence.entity.ChatSessionEntity;
import com.dataagent.persistence.mapper.ChatSessionMapper;
import org.springframework.stereotype.Service;

/** 会话表操作，跨表事务由 PostgresConversationStore 统一控制。 */
@Service
public class ChatSessionPersistenceService extends ServiceImpl<ChatSessionMapper, ChatSessionEntity> {
    /** 每次受理或结束提问时由数据库更新最近活动时间。 */
    private static final String TOUCH_TIMESTAMP = "updated_at = CURRENT_TIMESTAMP";
    /** 最近会话接口最多返回 50 项。 */
    private static final String RECENT_LIMIT = "LIMIT 50";
    private static final String FOR_UPDATE = "FOR UPDATE";

    public boolean createIfAbsent(UUID userId, String sessionId, String title) {
        return getBaseMapper().createIfAbsent(userId, sessionId, title) == 1;
    }

    public boolean bindOds(UUID userId, String sessionId, UUID id, long scopeVersion) {
        return lambdaUpdate().eq(ChatSessionEntity::getUserId, userId)
                .eq(ChatSessionEntity::getSessionId, sessionId)
                .isNull(ChatSessionEntity::getOdsSourceId)
                .set(ChatSessionEntity::getOdsSourceId, id)
                .set(ChatSessionEntity::getOdsScopeVersion, scopeVersion).update();
    }

    public boolean lock(UUID userId, String sessionId) {
        return lambdaQuery()
                .select(ChatSessionEntity::getSessionId)
                .eq(ChatSessionEntity::getUserId, userId)
                .eq(ChatSessionEntity::getSessionId, sessionId)
                .last(FOR_UPDATE)
                .one() != null;
    }

    public ChatSessionEntity find(UUID userId, String sessionId) {
        return lambdaQuery().eq(ChatSessionEntity::getUserId, userId)
                .eq(ChatSessionEntity::getSessionId, sessionId).one();
    }

    public Map<String, String> titlesBySessionIds(UUID userId, Collection<String> sessionIds) {
        if (sessionIds.isEmpty()) return Map.of();
        return lambdaQuery()
                .select(ChatSessionEntity::getSessionId, ChatSessionEntity::getTitle)
                .eq(ChatSessionEntity::getUserId, userId)
                .in(ChatSessionEntity::getSessionId, sessionIds)
                .list()
                .stream()
                .collect(Collectors.toMap(ChatSessionEntity::getSessionId, ChatSessionEntity::getTitle));
    }

    public void delete(UUID userId, String sessionId) {
        lambdaUpdate().eq(ChatSessionEntity::getUserId, userId)
                .eq(ChatSessionEntity::getSessionId, sessionId).remove();
    }

    public boolean rename(UUID userId, String sessionId, String title) {
        return lambdaUpdate().eq(ChatSessionEntity::getUserId, userId)
                .eq(ChatSessionEntity::getSessionId, sessionId).set(ChatSessionEntity::getTitle, title).update();
    }

    public void touch(UUID userId, String sessionId) {
        lambdaUpdate().eq(ChatSessionEntity::getUserId, userId).eq(ChatSessionEntity::getSessionId, sessionId).setSql(TOUCH_TIMESTAMP).update();
    }

    public List<ChatSessionEntity> recent(UUID userId) {
        return lambdaQuery().eq(ChatSessionEntity::getUserId, userId).orderByDesc(ChatSessionEntity::getUpdatedAt)
                .orderByAsc(ChatSessionEntity::getSessionId).last(RECENT_LIMIT).list();
    }
}
