package com.metricplatform.runtimeimpl.persistence.service;

import java.util.UUID;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.metricplatform.runtimeimpl.persistence.entity.HistoryMessageEntity;
import com.metricplatform.runtimeimpl.persistence.mapper.HistoryMessageMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.session.EventType;
import org.springframework.ai.session.SessionEvent;
import org.springframework.ai.session.support.SessionEventCodec;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/** 保存运行消息并按写入顺序读取，沿用既有事件的消息编码。 */
@Service
@RequiredArgsConstructor
public class HistoryMessageService extends ServiceImpl<HistoryMessageMapper, HistoryMessageEntity> {
    private static final String RUN_ID = "runId";
    private final HistorySessionService sessions;
    private final SessionEventCodec codec = new SessionEventCodec(JsonMapper.builder().build());

    @Transactional
    public void append(UUID userId, String sessionId, String runId, Message message) {
        SessionEvent event = SessionEvent.builder().sessionId(sessionId).message(message).build();
        SessionEventCodec.EncodedEvent encoded = codec.encode(event);
        HistoryMessageEntity row = new HistoryMessageEntity();
        row.setUserId(userId);
        row.setId(event.getId());
        row.setSessionId(event.getSessionId());
        row.setTimestamp(LocalDateTime.ofInstant(event.getTimestamp(), ZoneOffset.UTC));
        row.setEventType(encoded.type().name());
        row.setMessageType(event.getMessageType().name());
        row.setMessageContent(encoded.text());
        row.setPayload(encoded.payload());
        row.setMetadata(codec.toJson(Map.of(RUN_ID, runId)));
        sessions.advanceVersion(userId, event.getSessionId());
        save(row);
    }

    public Map<String, List<Message>> messagesByRun(UUID userId, String sessionId) {
        Map<String, List<Message>> messages = new LinkedHashMap<>();
        List<HistoryMessageEntity> rows = lambdaQuery().eq(HistoryMessageEntity::getUserId, userId).eq(HistoryMessageEntity::getSessionId, sessionId)
                .isNotNull(HistoryMessageEntity::getMessageType).orderByAsc(HistoryMessageEntity::getSeq).list();
        for (HistoryMessageEntity row : rows) {
            EventType type = EventType.of(row.getEventType());
            if (type.canCarryMessage() && codec.fromJsonMap(row.getMetadata()).get(RUN_ID) instanceof String runId) {
                SessionEventCodec.EncodedEvent encoded = new SessionEventCodec.EncodedEvent(
                        type, MessageType.valueOf(row.getMessageType()),
                        row.getMessageContent(), row.getPayload());
                Message message = codec.decode(encoded).id(row.getId()).sessionId(sessionId).build().getMessage();
                messages.computeIfAbsent(runId, key -> new ArrayList<>()).add(message);
            }
        }
        return messages;
    }
}
