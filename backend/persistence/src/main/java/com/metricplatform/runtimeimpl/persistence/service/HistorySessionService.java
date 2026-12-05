package com.metricplatform.runtimeimpl.persistence.service;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.metricplatform.runtimeimpl.persistence.entity.HistorySessionEntity;
import com.metricplatform.runtimeimpl.persistence.mapper.HistorySessionMapper;
import org.springframework.stereotype.Service;

/** 管理保存历史消息的会话行，生命周期与业务会话一致。 */
@Service
public class HistorySessionService extends ServiceImpl<HistorySessionMapper, HistorySessionEntity> {
    public void createIfAbsent(UUID userId, String sessionId) {
        getBaseMapper().createIfAbsent(userId, sessionId, LocalDateTime.now(ZoneOffset.UTC));
    }

    public HistorySessionEntity find(UUID userId, String sessionId) {
        return lambdaQuery().eq(HistorySessionEntity::getUserId, userId)
                .eq(HistorySessionEntity::getId, sessionId).one();
    }

    /** 追加消息时先锁定会话行，再由数据库分配事件序号。 */
    public void advanceVersion(UUID userId, String sessionId) {
        lambdaUpdate().eq(HistorySessionEntity::getUserId, userId).eq(HistorySessionEntity::getId, sessionId)
                .setIncrBy(HistorySessionEntity::getEventVersion, 1).update();
    }
}
