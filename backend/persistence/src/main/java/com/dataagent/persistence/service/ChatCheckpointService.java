package com.dataagent.persistence.service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

import com.alibaba.fastjson2.JSONObject;
import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.dataagent.model.persistence.Checkpoint;
import com.dataagent.model.persistence.CheckpointState;
import com.dataagent.model.persistence.CheckpointState.SystemState;
import com.dataagent.model.persistence.CheckpointState.ChatOrigin;
import com.dataagent.model.workflow.PendingQuestion;
import com.dataagent.runtime.persistence.CheckpointSaver;
import com.dataagent.persistence.entity.ChatCheckpointEntity;
import com.dataagent.persistence.mapper.ChatCheckpointMapper;
import org.springframework.ai.chat.messages.Message;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 按会话存取完整 Agent 状态，所有快照列均用 Fastjson2 读写。 */
@Service
public class ChatCheckpointService extends ServiceImpl<ChatCheckpointMapper, ChatCheckpointEntity> implements CheckpointSaver {
    @Override
    public Optional<Checkpoint> getLatestCompleted(UUID userId, String sessionId) {
        return Optional.ofNullable(getBaseMapper().latestCompleted(userId, sessionId)).map(this::decode);
    }

    @Override
    public Optional<Checkpoint> getLatest(UUID userId, String sessionId) {
        return lambdaQuery().eq(ChatCheckpointEntity::getUserId, userId).eq(ChatCheckpointEntity::getSessionId, sessionId)
                .orderByDesc(ChatCheckpointEntity::getCheckpointId).last("LIMIT 1").oneOpt().map(this::decode);
    }

    @Override
    @Transactional
    public Checkpoint put(UUID userId, String sessionId, String runId, CheckpointState state) {
        List<JSONObject> messages = state.system().messages().stream().map(CheckpointJson::encodeMessage).toList();
        Map<String, Object> workflow = mapChildMessages(state.system().workflow(),
                childMessages -> childMessages.stream().map(Message.class::cast).map(CheckpointJson::encodeMessage).toList());
        if (state.system().chatPending() != null) {
            workflow = new LinkedHashMap<>(workflow);
            workflow.put("chatPending", state.system().chatPending());
            if (state.system().chatOrigin() != null) workflow.put("chatOrigin", state.system().chatOrigin());
        }
        return decode(getBaseMapper().insertSnapshot(userId, sessionId, runId,
                CheckpointJson.write(messages), CheckpointJson.write(workflow), CheckpointJson.write(state.businessData())));
    }

    private Checkpoint decode(ChatCheckpointEntity row) {
        List<Message> messages = CheckpointJson.readMessages(row.getModelMessages());
        JSONObject stored = CheckpointJson.readObject(row.getWorkflowState());
        PendingQuestion pending = stored.getObject("chatPending", PendingQuestion.class);
        stored.remove("chatPending");
        ChatOrigin origin = stored.getObject("chatOrigin", ChatOrigin.class);
        stored.remove("chatOrigin");
        Map<String, Object> workflow = mapChildMessages(stored, CheckpointJson::decodeMessages);
        CheckpointState state = new CheckpointState(new SystemState(messages, workflow, pending, origin), CheckpointJson.readObject(row.getBusinessData()));
        return new Checkpoint(row.getCheckpointId(), row.getSessionId(), row.getRunId(), state, row.getCreatedAt());
    }

    private static Map<String, Object> mapChildMessages(Map<String, Object> workflow, Function<List<?>, List<?>> convert) {
        if (!(workflow.get("child") instanceof Map<?, ?> child)) return workflow;
        Map<Object, Object> savedChild = new LinkedHashMap<>(child);
        savedChild.put("messages", convert.apply((List<?>) child.get("messages")));
        Map<String, Object> savedWorkflow = new LinkedHashMap<>(workflow);
        savedWorkflow.put("child", savedChild);
        return savedWorkflow;
    }
}
