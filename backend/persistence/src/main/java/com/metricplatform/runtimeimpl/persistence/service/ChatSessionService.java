package com.metricplatform.runtimeimpl.persistence.service;

import java.util.List;

import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.metricplatform.runtimeimpl.persistence.entity.ChatSessionEntity;
import com.metricplatform.runtimeimpl.persistence.mapper.ChatSessionMapper;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

/** 会话表操作；跨表事务由 ConversationStore 统一控制。 */
@Service
@Profile("!memory")
public class ChatSessionService extends ServiceImpl<ChatSessionMapper, ChatSessionEntity> {
    private static final String TOUCH_TIMESTAMP = "updated_at = CURRENT_TIMESTAMP";
    private static final String RECENT_LIMIT = "LIMIT 50";

    public void createIfAbsent(String threadId, String title) {
        getBaseMapper().createIfAbsent(threadId, title);
    }

    public boolean lock(String threadId) {
        return getBaseMapper().lock(threadId) != null;
    }

    public void touch(String threadId) {
        lambdaUpdate().eq(ChatSessionEntity::getThreadId, threadId).setSql(TOUCH_TIMESTAMP).update();
    }

    public List<ChatSessionEntity> recent() {
        return lambdaQuery().orderByDesc(ChatSessionEntity::getUpdatedAt)
                .orderByAsc(ChatSessionEntity::getThreadId).last(RECENT_LIMIT).list();
    }
}
