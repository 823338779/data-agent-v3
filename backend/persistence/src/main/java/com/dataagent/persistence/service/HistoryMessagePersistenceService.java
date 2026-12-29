package com.dataagent.persistence.service;

import com.alibaba.fastjson2.JSONObject;
import com.baomidou.mybatisplus.extension.toolkit.ChainWrappers;
import com.dataagent.model.agent.AgentEventType;
import com.dataagent.model.agent.ContextCompression;
import com.dataagent.model.persistence.ConversationHistoryEvent;
import com.dataagent.model.workflow.WorkflowNodeProgress;
import com.dataagent.persistence.entity.HistoryMessageEntity;
import com.dataagent.persistence.mapper.HistoryMessageMapper;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.session.EventType;
import org.springframework.ai.session.SessionEvent;
import org.springframework.stereotype.Service;

/** 使用 Fastjson2 保存运行消息，读取时按写入顺序归入对应的运行。 */
@Service
@RequiredArgsConstructor
public class HistoryMessagePersistenceService {
    private static final String RUN_ID = "runId";
    private static final String ITERATION = "iteration";
    private static final String WORKFLOW_NODE = AgentEventType.WORKFLOW_NODE.name();
    private static final String CONTEXT_COMPRESSION = AgentEventType.CONTEXT_COMPRESSION.name();
    private final HistoryMessageMapper mapper;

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
        mapper.insert(row);
    }

    public void appendNode(UUID userId, String sessionId, String runId, WorkflowNodeProgress node) {
        appendProgress(userId, sessionId, WORKFLOW_NODE, node, Map.of(RUN_ID, runId));
    }

    public void appendCompression(UUID userId, String sessionId, String runId, int iteration, ContextCompression compression) {
        appendProgress(userId, sessionId, CONTEXT_COMPRESSION, compression, Map.of(RUN_ID, runId, ITERATION, iteration));
    }

    /** 进度事件占用会话事件序号，不占用模型消息序号，也不参与工具回执配对。 */
    private void appendProgress(UUID userId, String sessionId, String type, Object progress, Map<String, Object> metadata) {
        HistoryMessageEntity row = new HistoryMessageEntity();
        row.setUserId(userId);
        row.setMessageId(UUID.randomUUID().toString());
        row.setSessionId(sessionId);
        row.setOccurredAt(LocalDateTime.now(ZoneOffset.UTC));
        row.setEventType(type);
        row.setMessagePayloadJson(CheckpointJsonCodec.write(progress));
        row.setEventMetadataJson(CheckpointJsonCodec.write(metadata));
        mapper.insert(row);
    }

    public Map<String, List<ConversationHistoryEvent>> eventsByRun(UUID userId, String sessionId) {
        Map<String, List<ConversationHistoryEvent>> events = new LinkedHashMap<>();
        List<HistoryMessageEntity> rows = ChainWrappers.lambdaQueryChain(mapper)
                .eq(HistoryMessageEntity::getUserId, userId)
                .eq(HistoryMessageEntity::getSessionId, sessionId)
                .and(query -> query.isNotNull(HistoryMessageEntity::getMessageType)
                        .or().in(HistoryMessageEntity::getEventType, WORKFLOW_NODE, CONTEXT_COMPRESSION))
                .orderByAsc(HistoryMessageEntity::getHistorySequence)
                .list();
        for (HistoryMessageEntity row : rows) {
            JSONObject metadata = CheckpointJsonCodec.readObject(row.getEventMetadataJson());
            String runId = metadata.getString(RUN_ID);
            List<ConversationHistoryEvent> run = events.computeIfAbsent(runId, key -> new ArrayList<>());
            JSONObject payload = CheckpointJsonCodec.readObject(row.getMessagePayloadJson());
            if (WORKFLOW_NODE.equals(row.getEventType())) {
                run.add(new ConversationHistoryEvent(null, payload.to(WorkflowNodeProgress.class)));
            } else if (CONTEXT_COMPRESSION.equals(row.getEventType())) {
                run.add(new ConversationHistoryEvent(null, null, metadata.getIntValue(ITERATION), payload.to(ContextCompression.class)));
            } else if (EventType.of(row.getEventType()).canCarryMessage()) {
                Message message = CheckpointJsonCodec.decodeMessage(MessageType.valueOf(row.getMessageType()), payload);
                run.add(new ConversationHistoryEvent(message, null));
            }
        }
        return events;
    }
}
