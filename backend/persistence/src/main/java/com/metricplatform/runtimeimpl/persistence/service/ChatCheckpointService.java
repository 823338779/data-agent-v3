package com.metricplatform.runtimeimpl.persistence.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.metricplatform.runtimeimpl.helper.ConversationTranscript;
import com.metricplatform.runtimeimpl.persistence.entity.ChatCheckpointEntity;
import com.metricplatform.runtimeimpl.persistence.mapper.ChatCheckpointMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.session.SessionEvent;
import org.springframework.ai.session.support.SessionEventCodec;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

/** 保存一次回答结束时的工作窗口，供同一会话的下一轮模型调用恢复。 */
@Service
@RequiredArgsConstructor
public class ChatCheckpointService extends ServiceImpl<ChatCheckpointMapper, ChatCheckpointEntity> {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final SessionEventCodec codec = new SessionEventCodec(JSON);
    private final HistoryMessageService history;

    public void append(String sessionId, String runId, List<Message> messages) {
        var encoded = messages.stream()
                .map(message -> codec.encode(SessionEvent.builder().sessionId(sessionId).message(message).build()))
                .toList();
        getBaseMapper().append(sessionId, runId, JSON.writeValueAsString(new CheckpointState(encoded)));
    }

    /** 从最新快照恢复工作消息，再接上游标之后已确认的回复和成对的工具调用。 */
    public Optional<List<Message>> restoreLatest(String sessionId) {
        var latest = lambdaQuery().select(ChatCheckpointEntity::getHistorySeq, ChatCheckpointEntity::getStateData)
                .eq(ChatCheckpointEntity::getSessionId, sessionId)
                .orderByDesc(ChatCheckpointEntity::getCheckpointId).last("LIMIT 1").one();
        if (latest == null) return Optional.empty();

        var state = JSON.readValue(latest.getStateData(), CheckpointState.class);
        List<Message> restored = new ArrayList<>();
        for (var message : state.messages()) {
            restored.add(codec.decode(message).sessionId(sessionId).build().getMessage());
        }
        for (var turn : history.messagesByRunAfter(sessionId, latest.getHistorySeq()).values()) {
            restored.addAll(ConversationTranscript.replayTurn(turn));
        }
        return Optional.of(restored);
    }

    private record CheckpointState(List<SessionEventCodec.EncodedEvent> messages) {}
}
