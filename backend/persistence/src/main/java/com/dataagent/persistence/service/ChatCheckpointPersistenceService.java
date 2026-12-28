package com.dataagent.persistence.service;

import com.alibaba.fastjson2.JSONObject;
import com.baomidou.mybatisplus.extension.toolkit.ChainWrappers;
import com.dataagent.model.agent.AgentState;
import com.dataagent.model.chat.PendingToolBatch;
import com.dataagent.persistence.entity.ChatCheckpointEntity;
import com.dataagent.persistence.mapper.ChatCheckpointMapper;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.chat.messages.Message;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 按会话原位存取唯一当前 Agent 状态快照，所有快照列均用 Fastjson2 读写。 */
@Service
@RequiredArgsConstructor
public class ChatCheckpointPersistenceService {
    private final ChatCheckpointMapper mapper;

    public Optional<ChatCheckpointEntity> getLatestCompleted(UUID userId, String sessionId) {
        return ChainWrappers.lambdaQueryChain(mapper)
                .eq(ChatCheckpointEntity::getUserId, userId)
                .eq(ChatCheckpointEntity::getSessionId, sessionId)
                .exists("""
                        SELECT 1 FROM chat_run r
                        WHERE r.user_id = chat_checkpoint.user_id
                          AND r.session_id = chat_checkpoint.session_id
                          AND r.run_id = chat_checkpoint.run_id
                          AND r.status = 'COMPLETED'
                          AND NOT r.is_deleted
                        """)
                .oneOpt();
    }

    @Transactional
    public void put(UUID userId, String sessionId, String runId, AgentState state) {
        List<JSONObject> encodedMessages = state.messages().stream().map(CheckpointJsonCodec::encodeMessage).toList();
        PendingToolBatch pending = state.getPendingToolBatch();
        String messagesJson = CheckpointJsonCodec.write(encodedMessages);
        String pendingBatchJson = pending == null ? null : CheckpointJsonCodec.write(CheckpointJsonCodec.encodePendingBatch(pending));
        String businessDataJson = CheckpointJsonCodec.write(state.getBusinessData());

        Optional<ChatCheckpointEntity> existing = ChainWrappers.lambdaQueryChain(mapper)
                .eq(ChatCheckpointEntity::getUserId, userId)
                .eq(ChatCheckpointEntity::getSessionId, sessionId)
                .oneOpt();
        if (existing.isPresent()) {
            ChatCheckpointEntity row = existing.get();
            row.setRunId(runId);
            row.setModelMessagesJson(messagesJson);
            row.setPendingToolBatchJson(pendingBatchJson);
            row.setBusinessDataJson(businessDataJson);
            mapper.updateById(row);
        } else {
            ChatCheckpointEntity row = new ChatCheckpointEntity();
            row.setUserId(userId);
            row.setSessionId(sessionId);
            row.setRunId(runId);
            row.setModelMessagesJson(messagesJson);
            row.setPendingToolBatchJson(pendingBatchJson);
            row.setBusinessDataJson(businessDataJson);
            mapper.insert(row);
        }
    }

    public AgentState decode(ChatCheckpointEntity row) {
        List<Message> messages = CheckpointJsonCodec.readMessages(row.getModelMessagesJson());
        AgentState state = new AgentState(messages, CheckpointJsonCodec.readObject(row.getBusinessDataJson()));
        if (row.getPendingToolBatchJson() != null) {
            CheckpointJsonCodec.restorePendingBatch(state, CheckpointJsonCodec.readObject(row.getPendingToolBatchJson()));
        }
        return state;
    }
}
