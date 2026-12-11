package com.dataagent.persistence.service;

import com.dataagent.model.persistence.RestoredToolBatch;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.alibaba.fastjson2.JSONObject;
import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.dataagent.model.persistence.Checkpoint;
import com.dataagent.model.persistence.CheckpointState;
import com.dataagent.model.persistence.AgentExecutionState;
import com.dataagent.model.chat.PendingToolBatch;
import com.dataagent.runtime.persistence.CheckpointStore;
import com.dataagent.persistence.entity.ChatCheckpointEntity;
import com.dataagent.persistence.mapper.ChatCheckpointMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.chat.messages.Message;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 按会话存取完整 Agent 状态，所有快照列均用 Fastjson2 读写。 */
@Service
@RequiredArgsConstructor
public class ChatCheckpointPersistenceService extends ServiceImpl<ChatCheckpointMapper, ChatCheckpointEntity> implements CheckpointStore {
    private final ChatRunPersistenceService chatRunPersistenceService;

    @Override
    public Optional<Checkpoint> getLatestCompleted(UUID userId, String sessionId) {
        // 供对话恢复使用：只选择属于已完成 Run 的快照，不是简单取最新写入。
        List<String> completedRunIds = chatRunPersistenceService.completedRunIds(userId, sessionId);
        if (completedRunIds.isEmpty()) return Optional.empty();
        return lambdaQuery()
                .eq(ChatCheckpointEntity::getUserId, userId)
                .eq(ChatCheckpointEntity::getSessionId, sessionId)
                .in(ChatCheckpointEntity::getRunId, completedRunIds)
                .orderByDesc(ChatCheckpointEntity::getCheckpointId)
                .last("LIMIT 1")
                .oneOpt()
                .map(this::decode);
    }

    @Override
    public Optional<Checkpoint> getLatest(UUID userId, String sessionId) {
        return lambdaQuery().eq(ChatCheckpointEntity::getUserId, userId).eq(ChatCheckpointEntity::getSessionId, sessionId)
                .orderByDesc(ChatCheckpointEntity::getCheckpointId).last("LIMIT 1").oneOpt().map(this::decode);
    }

    @Override
    @Transactional
    public Checkpoint put(UUID userId, String sessionId, String runId, CheckpointState state) {
        // 内部模型消息、待答问题和业务数据分别写入各自的字段。
        List<JSONObject> encodedMessages = state.executionState().messages().stream().map(CheckpointJsonCodec::encodeMessage).toList();
        PendingToolBatch pending = state.executionState().pendingToolBatch();
        ChatCheckpointEntity row = new ChatCheckpointEntity();
        row.setUserId(userId);
        row.setSessionId(sessionId);
        row.setRunId(runId);
        row.setModelMessagesJson(CheckpointJsonCodec.write(encodedMessages));
        // 断点整体写入原 pending_question 列，不新增表结构。
        row.setPendingToolBatchJson(pending == null ? null : CheckpointJsonCodec.write(CheckpointJsonCodec.encodePendingBatch(pending)));
        row.setBusinessDataJson(CheckpointJsonCodec.write(state.businessData()));
        save(row);
        return decode(getById(row.getCheckpointId()));
    }

    private Checkpoint decode(ChatCheckpointEntity row) {
        List<Message> messages = CheckpointJsonCodec.readMessages(row.getModelMessagesJson());
        AgentExecutionState system = new AgentExecutionState(messages, null);
        if (row.getPendingToolBatchJson() != null) {
            RestoredToolBatch restored = CheckpointJsonCodec.decodePendingBatch(
                    CheckpointJsonCodec.readObject(row.getPendingToolBatchJson()), messages);
            system = new AgentExecutionState(restored.messages(), restored.batch());
        }
        CheckpointState state = new CheckpointState(system, CheckpointJsonCodec.readObject(row.getBusinessDataJson()));
        return new Checkpoint(row.getCheckpointId(), row.getSessionId(), row.getRunId(), state, row.getCreatedAt());
    }
}
