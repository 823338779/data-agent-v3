package com.dataagent.persistence.service;

import java.util.UUID;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.dataagent.persistence.entity.HistoryMessageEntity;
import com.dataagent.persistence.mapper.HistoryMessageMapper;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.AssistantMessage;
import com.dataagent.model.chat.PendingQuestion;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.session.EventType;
import org.springframework.ai.session.SessionEvent;
import org.springframework.stereotype.Service;

/** 使用 Fastjson2 保存运行消息，读取时按写入顺序归入对应的运行。 */
@Service
public class HistoryMessagePersistenceService extends ServiceImpl<HistoryMessageMapper, HistoryMessageEntity> {
    private static final String RUN_ID = "runId";

    public void append(UUID userId, String sessionId, String runId, Message message) {
        SessionEvent event = SessionEvent.builder().sessionId(sessionId).message(message).build();
        HistoryMessageEntity row = new HistoryMessageEntity();
        row.setUserId(userId);
        row.setMessageId(event.getId());
        row.setSessionId(event.getSessionId());
        row.setOccurredAt(LocalDateTime.ofInstant(event.getTimestamp(), ZoneOffset.UTC));
        row.setEventType(event.getType().name());
        row.setMessageType(event.getMessageType().name());
        row.setMessagePayloadJson(CheckpointJsonCodec.write(CheckpointJsonCodec.encodeMessageBody(message)));
        row.setEventMetadataJson(CheckpointJsonCodec.write(Map.of(RUN_ID, runId)));
        save(row);
    }

    public Map<String, List<Message>> messagesByRun(UUID userId, String sessionId) {
        Map<String, List<Message>> messagesByRunId = new LinkedHashMap<>();
        List<HistoryMessageEntity> rows = lambdaQuery().eq(HistoryMessageEntity::getUserId, userId).eq(HistoryMessageEntity::getSessionId, sessionId)
                .isNotNull(HistoryMessageEntity::getMessageType).orderByAsc(HistoryMessageEntity::getHistorySequence).list();
        for (HistoryMessageEntity row : rows) {
            EventType type = EventType.of(row.getEventType());
            if (type.canCarryMessage() && CheckpointJsonCodec.readObject(row.getEventMetadataJson()).get(RUN_ID) instanceof String runId) {
                Message message = CheckpointJsonCodec.decodeMessage(MessageType.valueOf(row.getMessageType()),
                        CheckpointJsonCodec.readObject(row.getMessagePayloadJson()));
                messagesByRunId.computeIfAbsent(runId, key -> new ArrayList<>()).add(message);
            }
        }
        return messagesByRunId;
    }
}
