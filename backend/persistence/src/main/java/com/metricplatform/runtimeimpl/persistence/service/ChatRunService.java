package com.metricplatform.runtimeimpl.persistence.service;

import java.util.List;

import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.metricplatform.runtimeimpl.persistence.ConversationStore.Status;
import com.metricplatform.runtimeimpl.persistence.entity.ChatRunEntity;
import com.metricplatform.runtimeimpl.persistence.mapper.ChatRunMapper;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

/** Run 表的状态转换与历史顺序。 */
@Service
@Profile("!memory")
public class ChatRunService extends ServiceImpl<ChatRunMapper, ChatRunEntity> {
    private static final String FINISH_TIMESTAMP = "finished_at = CURRENT_TIMESTAMP";

    public boolean hasActive(String threadId) {
        return lambdaQuery().eq(ChatRunEntity::getThreadId, threadId)
                .eq(ChatRunEntity::getStatus, Status.RUNNING.name()).exists();
    }

    public void create(String runId, String threadId) {
        ChatRunEntity row = new ChatRunEntity();
        row.setRunId(runId);
        row.setThreadId(threadId);
        row.setStatus(Status.RUNNING.name());
        if (!save(row)) throw new IllegalStateException("运行未保存");
    }

    public String lockActive(String runId) {
        return getBaseMapper().lockActive(runId);
    }

    public boolean finish(String runId, Status status, String note) {
        return lambdaUpdate().eq(ChatRunEntity::getRunId, runId).eq(ChatRunEntity::getStatus, Status.RUNNING.name())
                .set(ChatRunEntity::getStatus, status.name()).set(ChatRunEntity::getNote, note)
                .setSql(FINISH_TIMESTAMP).update();
    }

    public List<ChatRunEntity> forThread(String threadId) {
        return lambdaQuery().eq(ChatRunEntity::getThreadId, threadId).orderByAsc(ChatRunEntity::getRunNo).list();
    }

    public void interruptActive(String note) {
        lambdaUpdate().eq(ChatRunEntity::getStatus, Status.RUNNING.name())
                .set(ChatRunEntity::getStatus, Status.INTERRUPTED.name())
                .set(ChatRunEntity::getNote, note).setSql(FINISH_TIMESTAMP).update();
    }
}
