package com.metricplatform.runtimeimpl.persistence.service;

import java.util.List;
import java.util.UUID;

import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.metricplatform.runtimeimpl.persistence.ConversationStore.Entry;
import com.metricplatform.runtimeimpl.persistence.entity.ChatMessageEntity;
import com.metricplatform.runtimeimpl.persistence.mapper.ChatMessageMapper;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

/** 消息行与存储接口之间的映射，以及固定会话的批量读取。 */
@Service
@Profile("!memory")
public class ChatMessageService extends ServiceImpl<ChatMessageMapper, ChatMessageEntity> {
    private static final String BY_THREAD =
            "SELECT 1 FROM chat_run WHERE chat_run.run_id = chat_message.run_id AND chat_run.thread_id = {0}";

    public void append(String runId, Entry entry) {
        ChatMessageEntity row = new ChatMessageEntity();
        row.setId(UUID.randomUUID().toString());
        row.setRunId(runId);
        row.setMessageSeq(entry.seq());
        row.setRole(entry.role());
        row.setContent(entry.text());
        row.setIteration(entry.iteration());
        row.setCallsJson(entry.callsJson());
        row.setAssistantSeq(entry.assistantSeq());
        row.setCallId(entry.callId());
        row.setToolName(entry.toolName());
        row.setSuccess(entry.success());
        row.setDurationMs(entry.durationMs());
        row.setPartial(entry.partial());
        if (!save(row)) throw new IllegalStateException("消息未保存");
    }

    public List<ChatMessageEntity> forThread(String threadId) {
        // 绑定 threadId 后一次读取，避免按 Run 逐条查消息或把整个历史的 ID 拼成 IN 列表。
        return lambdaQuery().exists(BY_THREAD, threadId)
                .orderByAsc(ChatMessageEntity::getRunId, ChatMessageEntity::getMessageSeq).list();
    }
}
