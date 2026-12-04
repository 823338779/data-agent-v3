package com.metricplatform.runtimeimpl.persistence.service;

import java.util.List;

import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.metricplatform.runtimeimpl.persistence.entity.ChatSessionEntity;
import com.metricplatform.runtimeimpl.persistence.mapper.ChatSessionMapper;
import org.springframework.stereotype.Service;

/** 会话表操作，跨表事务由 PostgresSaver 统一控制。 */
@Service
public class ChatSessionService extends ServiceImpl<ChatSessionMapper, ChatSessionEntity> {
    /** 每次受理或结束提问时由数据库更新最近活动时间。 */
    private static final String TOUCH_TIMESTAMP = "updated_at = CURRENT_TIMESTAMP";
    /** 最近会话接口最多返回 50 项。 */
    private static final String RECENT_LIMIT = "LIMIT 50";

    public boolean createIfAbsent(String sessionId, String title) {
        return getBaseMapper().createIfAbsent(sessionId, title) == 1;
    }

    public boolean lock(String sessionId) {
        return getBaseMapper().lock(sessionId) != null;
    }

    public void touch(String sessionId) {
        lambdaUpdate().eq(ChatSessionEntity::getSessionId, sessionId).setSql(TOUCH_TIMESTAMP).update();
    }

    public List<ChatSessionEntity> recent() {
        return lambdaQuery().orderByDesc(ChatSessionEntity::getUpdatedAt)
                .orderByAsc(ChatSessionEntity::getSessionId).last(RECENT_LIMIT).list();
    }
}
