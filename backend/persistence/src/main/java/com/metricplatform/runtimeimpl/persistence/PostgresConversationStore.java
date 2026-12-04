package com.metricplatform.runtimeimpl.persistence;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import com.metricplatform.runtimeimpl.persistence.entity.ChatMessageEntity;
import com.metricplatform.runtimeimpl.persistence.entity.ChatSessionEntity;
import com.metricplatform.runtimeimpl.persistence.service.ChatMessageService;
import com.metricplatform.runtimeimpl.persistence.service.ChatRunService;
import com.metricplatform.runtimeimpl.persistence.service.ChatSessionService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** 跨表事务的入口；不在模型或工具调用期间持有数据库事务。 */
@Service
class PostgresConversationStore implements ConversationStore {
    private static final String RESTART_NOTE = "服务重启，本轮已中断。";

    private final ChatSessionService sessions;
    private final ChatRunService runs;
    private final ChatMessageService messages;

    PostgresConversationStore(ChatSessionService sessions, ChatRunService runs, ChatMessageService messages) {
        this.sessions = sessions;
        this.runs = runs;
        this.messages = messages;
    }

    @Override
    @Transactional
    public Start begin(String threadId, String question) {
        String title = question.strip().replaceAll("\\s+", " ");
        int end = title.offsetByCodePoints(0, Math.min(title.codePointCount(0, title.length()), 28));
        sessions.createIfAbsent(threadId, title.substring(0, end));
        sessions.lock(threadId);
        if (runs.hasActive(threadId)) throw new Conflict();
        List<Run> history = readRuns(threadId);
        String id = UUID.randomUUID().toString();
        runs.create(id, threadId);
        messages.append(id, Entry.user(question));
        sessions.touch(threadId);
        return new Start(id, history);
    }

    @Override
    @Transactional
    public void append(String runId, Entry entry) {
        activeThread(runId);
        messages.append(runId, entry);
    }

    @Override
    @Transactional
    public void finish(String runId, Status status, String note, Entry finalEntry) {
        if (status == Status.RUNNING) throw new IllegalArgumentException("必须提交终态");
        String threadId = activeThread(runId);
        if (finalEntry != null) messages.append(runId, finalEntry);
        if (!runs.finish(runId, status, note)) throw new IllegalStateException("运行已结束");
        sessions.touch(threadId);
    }

    @Override
    public List<Summary> recent() {
        return sessions.recent().stream().map(PostgresConversationStore::summary).toList();
    }

    @Override
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Optional<Snapshot> snapshot(String threadId) {
        return Optional.ofNullable(sessions.getById(threadId))
                .map(session -> new Snapshot(summary(session), readRuns(threadId)));
    }

    @Override
    @Transactional
    public void clear(String threadId) {
        if (!sessions.lock(threadId)) return;
        if (runs.hasActive(threadId)) throw new Conflict();
        sessions.removeById(threadId);
    }

    @Override
    public void interruptActive() {
        // 单实例冷启动：上一个进程留下的活动 Run 不会自动重放。
        runs.interruptActive(RESTART_NOTE);
    }

    private List<Run> readRuns(String threadId) {
        Map<String, List<Entry>> entries = new HashMap<>();
        for (ChatMessageEntity row : messages.forThread(threadId)) {
            entries.computeIfAbsent(row.getRunId(), key -> new ArrayList<>()).add(new Entry(row.getMessageSeq(),
                    row.getRole(), row.getContent(), row.getIteration(), row.getCallsJson(), row.getAssistantSeq(),
                    row.getCallId(), row.getToolName(), row.getSuccess(), row.getDurationMs(), row.isPartial()));
        }
        return runs.forThread(threadId).stream().map(row -> new Run(row.getRunId(), Status.valueOf(row.getStatus()),
                row.getNote(), List.copyOf(entries.getOrDefault(row.getRunId(), List.of())))).toList();
    }

    private String activeThread(String runId) {
        String thread = runs.lockActive(runId);
        if (thread == null) throw new IllegalStateException("运行不存在或已结束");
        return thread;
    }

    private static Summary summary(ChatSessionEntity row) {
        return new Summary(row.getThreadId(), row.getTitle(), row.getUpdatedAt());
    }
}
