package com.dataagent.persistence.service;

import java.util.UUID;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.dataagent.model.persistence.Checkpoint;
import com.dataagent.model.persistence.CheckpointState;
import com.dataagent.model.persistence.CheckpointState.SystemState;
import com.dataagent.runtime.persistence.CheckpointSaver;
import com.dataagent.persistence.entity.ChatCheckpointEntity;
import com.dataagent.persistence.mapper.ChatCheckpointMapper;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.session.SessionEvent;
import org.springframework.ai.session.support.SessionEventCodec;
import org.springframework.ai.session.support.SessionEventCodec.EncodedEvent;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JsonGenerator;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.ValueSerializer;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.module.SimpleModule;

/** 按会话存取完整 Agent 状态，消息沿用 SessionEventCodec 的格式。 */
@Service
public class ChatCheckpointService extends ServiceImpl<ChatCheckpointMapper, ChatCheckpointEntity> implements CheckpointSaver {
    private static final TypeReference<List<EncodedEvent>> MESSAGE_EVENTS = new TypeReference<>() {};
    private static final JsonMapper JSON = JsonMapper.builder().addModule(new SimpleModule()
            .addSerializer(Double.class, new FloatingPointSerializer())
            .addSerializer(Float.class, new FloatingPointSerializer())
            .addSerializer(BigDecimal.class, new FloatingPointSerializer())).build();
    private final SessionEventCodec codec = new SessionEventCodec(JSON);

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
        List<EncodedEvent> messages = state.system().messages().stream()
                .map(message -> encodeMessage(sessionId, message)).toList();
        Map<String, Object> workflow = mapChildMessages(state.system().workflow(),
                message -> encodeMessage(sessionId, (Message) message));
        return decode(getBaseMapper().insertSnapshot(userId, sessionId, runId,
                JSON.writeValueAsString(messages), JSON.writeValueAsString(workflow),
                JSON.writeValueAsString(state.businessData())));
    }

    private Checkpoint decode(ChatCheckpointEntity row) {
        String sessionId = row.getSessionId();
        List<Message> messages = JSON.readValue(row.getModelMessages(), MESSAGE_EVENTS).stream()
                .map(event -> decodeMessage(sessionId, event)).toList();
        Map<String, Object> workflow = mapChildMessages(codec.fromJsonMap(row.getWorkflowState()),
                value -> decodeMessage(sessionId, JSON.convertValue(value, EncodedEvent.class)));
        CheckpointState state = new CheckpointState(new SystemState(messages, workflow),
                codec.fromJsonMap(row.getBusinessData()));
        return new Checkpoint(row.getCheckpointId(), sessionId, row.getRunId(), state, row.getCreatedAt());
    }

    private EncodedEvent encodeMessage(String sessionId, Message message) {
        return codec.encode(SessionEvent.builder().sessionId(sessionId).message(message).build());
    }

    private Message decodeMessage(String sessionId, EncodedEvent event) {
        return codec.decode(event).sessionId(sessionId).build().getMessage();
    }

    private static Map<String, Object> mapChildMessages(Map<String, Object> workflow, Function<Object, ?> convert) {
        if (!(workflow.get("child") instanceof Map<?, ?> child)) return workflow;
        Map<Object, Object> savedChild = new LinkedHashMap<>(child);
        savedChild.put("messages", ((List<?>) child.get("messages")).stream().map(convert).toList());
        Map<String, Object> savedWorkflow = new LinkedHashMap<>(workflow);
        savedWorkflow.put("child", savedChild);
        return savedWorkflow;
    }

    /** 保留小数位，保证恢复快照时浮点数仍解码为 Double。 */
    private static final class FloatingPointSerializer extends ValueSerializer<Number> {
        @Override
        public void serialize(Number value, JsonGenerator generator, SerializationContext context) {
            BigDecimal decimal = new BigDecimal(value.toString());
            generator.writeNumber(decimal.setScale(Math.max(1, decimal.scale())).toPlainString());
        }
    }
}
