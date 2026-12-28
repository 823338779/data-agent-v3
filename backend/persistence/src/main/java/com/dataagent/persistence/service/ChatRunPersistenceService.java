package com.dataagent.persistence.service;

import com.alibaba.fastjson2.JSON;
import com.dataagent.model.plan.ExecutionPlan;
import java.util.List;
import java.util.UUID;

import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.dataagent.model.persistence.ConversationRunStatus;
import com.dataagent.persistence.entity.ChatRunEntity;
import com.dataagent.persistence.mapper.ChatRunMapper;
import org.springframework.stereotype.Service;

/** Run 表的状态转换与历史顺序。 */
@Service
public class ChatRunPersistenceService extends ServiceImpl<ChatRunMapper, ChatRunEntity> {
    /** 结束运行时由数据库写入的时间。 */
    private static final String FINISH_TIMESTAMP = "finished_at = CURRENT_TIMESTAMP";
    private static final String FOR_UPDATE = "FOR UPDATE";

    public void savePlan(UUID userId, String sessionId, String runId, ExecutionPlan plan) {
        boolean saved = lambdaUpdate().eq(ChatRunEntity::getUserId, userId).eq(ChatRunEntity::getSessionId, sessionId)
                .eq(ChatRunEntity::getRunId, runId).eq(ChatRunEntity::getRunStatus, ConversationRunStatus.RUNNING.name())
                .setSql("execution_plan_json = CAST({0} AS jsonb)", JSON.toJSONString(plan)).update();
        if (!saved) throw new IllegalStateException("无法更新当前运行的计划");
    }

    public ExecutionPlan latestPlan(UUID userId, String sessionId, String planId) {
        return lambdaQuery().eq(ChatRunEntity::getUserId, userId).eq(ChatRunEntity::getSessionId, sessionId)
                .apply("execution_plan_json ->> 'planId' = {0}", planId)
                .last("ORDER BY (execution_plan_json ->> 'version')::bigint DESC LIMIT 1")
                .oneOpt().map(this::readPlan).orElse(null);
    }

    public ExecutionPlan readPlan(ChatRunEntity row) {
        String plan = row.getExecutionPlanJson();
        return plan == null ? null : CheckpointJsonCodec.decodePlan(JSON.parseObject(plan));
    }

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
        // 与终态更新使用同一行锁，已经结束的 Run 不再接收追加消息。
        ChatRunEntity active = lambdaQuery()
                .select(ChatRunEntity::getSessionId)
                .eq(ChatRunEntity::getUserId, userId)
                .eq(ChatRunEntity::getRunId, runId)
                .eq(ChatRunEntity::getRunStatus, ConversationRunStatus.RUNNING.name())
                .last(FOR_UPDATE)
                .one();
        return active == null ? null : active.getSessionId();
    }

    public boolean bindWorkflowInstance(UUID userId, String sessionId, String runId, String instanceId) {
        return lambdaUpdate().eq(ChatRunEntity::getUserId, userId)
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

    public List<String> completedRunIds(UUID userId, String sessionId) {
        return lambdaQuery()
                .select(ChatRunEntity::getRunId)
                .eq(ChatRunEntity::getUserId, userId)
                .eq(ChatRunEntity::getSessionId, sessionId)
                .eq(ChatRunEntity::getRunStatus, ConversationRunStatus.COMPLETED.name())
                .list()
                .stream()
                .map(ChatRunEntity::getRunId)
                .toList();
    }

    public List<ChatRunEntity> activeForUser(UUID userId) {
        return lambdaQuery()
                .eq(ChatRunEntity::getUserId, userId)
                .eq(ChatRunEntity::getRunStatus, ConversationRunStatus.RUNNING.name())
                .list();
    }

    public boolean finish(UUID userId, String runId, ConversationRunStatus status, String note) {
        return lambdaUpdate().eq(ChatRunEntity::getUserId, userId).eq(ChatRunEntity::getRunId, runId).eq(ChatRunEntity::getRunStatus, ConversationRunStatus.RUNNING.name())
                .set(ChatRunEntity::getRunStatus, status.name()).set(ChatRunEntity::getStatusNote, note)
                .setSql(FINISH_TIMESTAMP).update();
    }

    public List<ChatRunEntity> forSession(UUID userId, String sessionId) {
        return lambdaQuery().eq(ChatRunEntity::getUserId, userId).eq(ChatRunEntity::getSessionId, sessionId).orderByAsc(ChatRunEntity::getRunSequence).list();
    }

    public List<ChatRunEntity> activeWithPlan() {
        return lambdaQuery().eq(ChatRunEntity::getRunStatus, ConversationRunStatus.RUNNING.name())
                .isNotNull(ChatRunEntity::getExecutionPlanJson).last(FOR_UPDATE).list();
    }

    public void interruptActive(String note) {
        lambdaUpdate().eq(ChatRunEntity::getRunStatus, ConversationRunStatus.RUNNING.name())
                .set(ChatRunEntity::getRunStatus, ConversationRunStatus.INTERRUPTED.name())
                .set(ChatRunEntity::getStatusNote, note).setSql(FINISH_TIMESTAMP).update();
    }
}
