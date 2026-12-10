package com.dataagent.persistence.service;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.dataagent.model.persistence.Checkpoint;
import com.dataagent.model.persistence.CheckpointState;
import com.dataagent.model.persistence.CheckpointState.SystemState;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.runtime.persistence.CheckpointSaver;
import com.dataagent.persistence.entity.ChatCheckpointEntity;
import com.dataagent.persistence.mapper.ChatCheckpointMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.chat.messages.Message;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 按会话存取完整 Agent 状态，所有快照列均用 Fastjson2 读写。 */
@Service
@RequiredArgsConstructor
public class ChatCheckpointService extends ServiceImpl<ChatCheckpointMapper, ChatCheckpointEntity> implements CheckpointSaver {
    private final ChatRunService runs;

    @Override
    public Optional<Checkpoint> getLatestCompleted(UUID userId, String sessionId) {
        // 供对话恢复使用：只选择属于已完成 Run 的快照，不是简单取最新写入。
        List<String> completedRunIds = runs.completedRunIds(userId, sessionId);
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
        List<JSONObject> messages = state.system().messages().stream().map(CheckpointJson::encodeMessage).toList();
        PendingQuestion pending = state.system().pendingQuestion();
        ChatCheckpointEntity row = new ChatCheckpointEntity();
        row.setUserId(userId);
        row.setSessionId(sessionId);
        row.setRunId(runId);
        row.setModelMessages(CheckpointJson.write(messages));
        row.setPendingQuestion(pending == null ? null : CheckpointJson.write(pending));
        row.setBusinessData(CheckpointJson.write(state.businessData()));
        save(row);
        return decode(getById(row.getCheckpointId()));
    }

    private Checkpoint decode(ChatCheckpointEntity row) {
        List<Message> messages = CheckpointJson.readMessages(row.getModelMessages());
        PendingQuestion question = JSON.parseObject(row.getPendingQuestion(), PendingQuestion.class);
        // 还原系统状态和业务数据的边界，不从历史工具卡片反推执行位置。
        SystemState system = new SystemState(messages, question);
        CheckpointState state = new CheckpointState(system, CheckpointJson.readObject(row.getBusinessData()));
        return new Checkpoint(row.getCheckpointId(), row.getSessionId(), row.getRunId(), state, row.getCreatedAt());
    }
}
