package com.metricplatform.runtimeimpl.persistence.service;

import java.util.UUID;
import java.util.List;

import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.metricplatform.runtimeimpl.persistence.ConversationRunStatus;
import com.metricplatform.runtimeimpl.persistence.entity.ChatRunEntity;
import com.metricplatform.runtimeimpl.persistence.mapper.ChatRunMapper;
import org.springframework.stereotype.Service;

/** Run 表的状态转换与历史顺序。 */
@Service
public class ChatRunService extends ServiceImpl<ChatRunMapper, ChatRunEntity> {
    /** 结束运行时由数据库写入的时间。 */
    private static final String FINISH_TIMESTAMP = "finished_at = CURRENT_TIMESTAMP";

    public boolean hasActive(UUID userId, String sessionId) {
        return lambdaQuery().eq(ChatRunEntity::getUserId, userId).eq(ChatRunEntity::getSessionId, sessionId)
                .eq(ChatRunEntity::getRunStatus, ConversationRunStatus.RUNNING.name()).exists();
    }

    public void create(UUID userId, String runId, String sessionId) {
        ChatRunEntity row = new ChatRunEntity();
        row.setUserId(userId);
        row.setRunId(runId);
        row.setSessionId(sessionId);
        row.setRunStatus(ConversationRunStatus.RUNNING.name());
        if (!save(row)) throw new IllegalStateException("运行未保存");
    }

    public String lockActive(UUID userId, String runId) {
        return getBaseMapper().lockActive(userId, runId);
    }

    public boolean finish(UUID userId, String runId, ConversationRunStatus status, String note) {
        return lambdaUpdate().eq(ChatRunEntity::getUserId, userId).eq(ChatRunEntity::getRunId, runId).eq(ChatRunEntity::getRunStatus, ConversationRunStatus.RUNNING.name())
                .set(ChatRunEntity::getRunStatus, status.name()).set(ChatRunEntity::getStatusNote, note)
                .setSql(FINISH_TIMESTAMP).update();
    }

    public List<ChatRunEntity> forSession(UUID userId, String sessionId) {
        return lambdaQuery().eq(ChatRunEntity::getUserId, userId).eq(ChatRunEntity::getSessionId, sessionId).orderByAsc(ChatRunEntity::getRunSequence).list();
    }

    public void interruptActive(String note) {
        lambdaUpdate().eq(ChatRunEntity::getRunStatus, ConversationRunStatus.RUNNING.name())
                .set(ChatRunEntity::getRunStatus, ConversationRunStatus.INTERRUPTED.name())
                .set(ChatRunEntity::getStatusNote, note).setSql(FINISH_TIMESTAMP).update();
    }
}
