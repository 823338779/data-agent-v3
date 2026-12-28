package com.dataagent.persistence.service;

import com.baomidou.mybatisplus.extension.toolkit.ChainWrappers;
import com.dataagent.model.persistence.ConversationRunStatus;
import com.dataagent.persistence.entity.ChatRunEntity;
import com.dataagent.persistence.mapper.ChatRunMapper;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** Run 表的状态转换与历史顺序。 */
@Service
@RequiredArgsConstructor
public class ChatRunPersistenceService {
    /** 结束运行时由数据库写入的时间。 */
    private static final String FINISH_TIMESTAMP = "finished_at = CURRENT_TIMESTAMP";
    private static final String FOR_UPDATE = "FOR UPDATE";

    private final ChatRunMapper mapper;

    public boolean hasActive(UUID userId, String sessionId) {
        return ChainWrappers.lambdaQueryChain(mapper)
                .eq(ChatRunEntity::getUserId, userId)
                .eq(ChatRunEntity::getSessionId, sessionId)
                .eq(ChatRunEntity::getRunStatus, ConversationRunStatus.RUNNING.name())
                .exists();
    }

    public void create(UUID userId, String runId, String sessionId) {
        ChatRunEntity row = new ChatRunEntity();
        row.setUserId(userId);
        row.setRunId(runId);
        row.setSessionId(sessionId);
        row.setRunStatus(ConversationRunStatus.RUNNING.name());
        if (mapper.insert(row) != 1) throw new IllegalStateException("运行未保存");
    }

    public ChatRunEntity findById(UUID userId, String runId) {
        return ChainWrappers.lambdaQueryChain(mapper)
                .eq(ChatRunEntity::getUserId, userId)
                .eq(ChatRunEntity::getRunId, runId)
                .one();
    }

    public String lockActive(UUID userId, String runId) {
        ChatRunEntity active = ChainWrappers.lambdaQueryChain(mapper)
                .select(ChatRunEntity::getSessionId)
                .eq(ChatRunEntity::getUserId, userId)
                .eq(ChatRunEntity::getRunId, runId)
                .eq(ChatRunEntity::getRunStatus, ConversationRunStatus.RUNNING.name())
                .last(FOR_UPDATE)
                .one();
        return active == null ? null : active.getSessionId();
    }

    public boolean bindWorkflowInstance(UUID userId, String sessionId, String runId, String instanceId) {
        return ChainWrappers.lambdaUpdateChain(mapper)
                .eq(ChatRunEntity::getUserId, userId)
                .eq(ChatRunEntity::getSessionId, sessionId)
                .eq(ChatRunEntity::getRunId, runId)
                .eq(ChatRunEntity::getRunStatus, ConversationRunStatus.RUNNING.name())
                .and(binding -> binding.isNull(ChatRunEntity::getWorkflowInstanceId)
                        .or().exists("""
                                SELECT 1 FROM workflow_instance previous
                                WHERE previous.instance_id = chat_run.workflow_instance_id
                                  AND previous.user_id = chat_run.user_id AND previous.session_id = chat_run.session_id
                                  AND previous.owner_run_id = chat_run.run_id
                                  AND previous.status = 'COMPLETED' AND NOT previous.is_deleted
                                """))
                .set(ChatRunEntity::getWorkflowInstanceId, instanceId)
                .update();
    }

    public List<ChatRunEntity> activeForUser(UUID userId) {
        return ChainWrappers.lambdaQueryChain(mapper)
                .eq(ChatRunEntity::getUserId, userId)
                .eq(ChatRunEntity::getRunStatus, ConversationRunStatus.RUNNING.name())
                .list();
    }

    public boolean finish(UUID userId, String runId, ConversationRunStatus status, String note) {
        return ChainWrappers.lambdaUpdateChain(mapper)
                .eq(ChatRunEntity::getUserId, userId)
                .eq(ChatRunEntity::getRunId, runId)
                .eq(ChatRunEntity::getRunStatus, ConversationRunStatus.RUNNING.name())
                .set(ChatRunEntity::getRunStatus, status.name())
                .set(ChatRunEntity::getStatusNote, note)
                .setSql(FINISH_TIMESTAMP)
                .update();
    }

    public List<ChatRunEntity> forSession(UUID userId, String sessionId) {
        return ChainWrappers.lambdaQueryChain(mapper)
                .eq(ChatRunEntity::getUserId, userId)
                .eq(ChatRunEntity::getSessionId, sessionId)
                .orderByAsc(ChatRunEntity::getRunSequence)
                .list();
    }

    public void interruptActive(String note) {
        ChainWrappers.lambdaUpdateChain(mapper)
                .eq(ChatRunEntity::getRunStatus, ConversationRunStatus.RUNNING.name())
                .set(ChatRunEntity::getRunStatus, ConversationRunStatus.INTERRUPTED.name())
                .set(ChatRunEntity::getStatusNote, note)
                .setSql(FINISH_TIMESTAMP)
                .update();
    }
}
