package com.metricplatform.runtimeimpl.persistence.service;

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
    public void append(String sessionId, String runId, Message message) {
        var event = SessionEvent.builder().sessionId(sessionId).message(message).build();
        var encoded = codec.encode(event);
        var row = new HistoryMessageEntity();
        row.setId(event.getId());
        row.setSessionId(event.getSessionId());
        row.setTimestamp(LocalDateTime.ofInstant(event.getTimestamp(), ZoneOffset.UTC));
        row.setEventType(encoded.type().name());
        row.setMessageType(event.getMessageType().name());
        row.setMessageContent(encoded.text());
        row.setPayload(encoded.payload());
        row.setMetadata(codec.toJson(Map.of(RUN_ID, runId)));
        sessions.advanceVersion(event.getSessionId());
        save(row);
    }

    public Map<String, List<Message>> messagesByRun(String sessionId) {
        return messagesByRunAfter(sessionId, 0);
    }

    /** 按运行分组读取原始历史中序号大于游标的消息。 */
    public Map<String, List<Message>> messagesByRunAfter(String sessionId, long sequence) {
        Map<String, List<Message>> messages = new LinkedHashMap<>();
        var rows = lambdaQuery().eq(HistoryMessageEntity::getSessionId, sessionId).gt(HistoryMessageEntity::getSeq, sequence)
                .isNotNull(HistoryMessageEntity::getMessageType).orderByAsc(HistoryMessageEntity::getSeq).list();
        for (var row : rows) {
            var type = EventType.of(row.getEventType());
            if (type.canCarryMessage() && codec.fromJsonMap(row.getMetadata()).get(RUN_ID) instanceof String runId) {
                var encoded = new SessionEventCodec.EncodedEvent(type, MessageType.valueOf(row.getMessageType()),
                        row.getMessageContent(), row.getPayload());
                var message = codec.decode(encoded).id(row.getId()).sessionId(sessionId).build().getMessage();
                messages.computeIfAbsent(runId, key -> new ArrayList<>()).add(message);
            }
        }
        return messages;
    }
}
