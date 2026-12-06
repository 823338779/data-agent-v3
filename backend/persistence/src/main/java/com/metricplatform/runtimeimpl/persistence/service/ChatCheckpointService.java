package com.metricplatform.runtimeimpl.persistence.service;

import java.util.UUID;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.metricplatform.runtimeimpl.persistence.Checkpoint;
import com.metricplatform.runtimeimpl.persistence.CheckpointSaver;
import com.metricplatform.runtimeimpl.persistence.entity.ChatCheckpointEntity;
import com.metricplatform.runtimeimpl.persistence.mapper.ChatCheckpointMapper;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.session.SessionEvent;
import org.springframework.ai.session.support.SessionEventCodec;
import org.springframework.ai.session.support.SessionEventCodec.EncodedEvent;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JsonGenerator;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.ValueSerializer;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.module.SimpleModule;

/** 按会话存取完整 Agent 状态，消息沿用 SessionEventCodec 的格式。 */
@Service
public class ChatCheckpointService extends ServiceImpl<ChatCheckpointMapper, ChatCheckpointEntity> implements CheckpointSaver {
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
    public Checkpoint put(UUID userId, String sessionId, String runId, Map<String, Object> state) {
        Map<String, Object> encoded = mapTranscripts(state, message -> codec.encode(
                SessionEvent.builder().sessionId(sessionId).message((Message) message).build()));
        return decode(getBaseMapper().insertSnapshot(userId, sessionId, runId, JSON.writeValueAsString(encoded)));
    }

    private Checkpoint decode(ChatCheckpointEntity row) {
        // JSON 整数恢复为 Integer / Long / BigInteger，有限浮点值恢复为 Double。
        var state = mapTranscripts(codec.fromJsonMap(row.getStateData()), value ->
                codec.decode(JSON.convertValue(value, EncodedEvent.class)).sessionId(row.getSessionId()).build().getMessage());
        return new Checkpoint(row.getCheckpointId(), row.getSessionId(), row.getRunId(), state, row.getCreatedAt());
    }

    private static Map<String, Object> mapTranscripts(Map<String, Object> state, Function<Object, Object> convert) {
        var snapshot = new LinkedHashMap<>(state);
        snapshot.put("messages", ((List<?>) state.get("messages")).stream().map(convert).toList());
        if (state.get("workflow") instanceof Map<?, ?> workflow && workflow.get("child") instanceof Map<?, ?> child) {
            var savedChild = new LinkedHashMap<Object, Object>(child);
            savedChild.put("messages", ((List<?>) child.get("messages")).stream().map(convert).toList());
            var savedWorkflow = new LinkedHashMap<Object, Object>(workflow);
            savedWorkflow.put("child", savedChild);
            snapshot.put("workflow", savedWorkflow);
        }
        return snapshot;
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
