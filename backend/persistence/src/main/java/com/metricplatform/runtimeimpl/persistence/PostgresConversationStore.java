package com.metricplatform.runtimeimpl.persistence;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import com.metricplatform.runtimeimpl.persistence.ConversationMapper.MessageRow;
import com.metricplatform.runtimeimpl.persistence.ConversationMapper.SessionRow;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** 每次写入单独提交，不在模型或工具调用期间持有数据库事务。 */
@Repository
class PostgresConversationStore implements ConversationStore {
    private final ConversationMapper rows;

    PostgresConversationStore(ConversationMapper rows) {
        this.rows = rows;
    }

    @Override
    @Transactional
    public Start begin(String threadId, String question) {
        String title = question.strip().replaceAll("\\s+", " ");
        int end = title.offsetByCodePoints(0, Math.min(title.codePointCount(0, title.length()), 28));
        rows.create(threadId, title.substring(0, end));
        rows.lockSession(threadId);
        if (rows.active(threadId)) throw new Conflict();
        List<Run> history = readRuns(threadId);
        String id = UUID.randomUUID().toString();
        rows.start(id, threadId);
        insert(id, Entry.user(question));
        rows.touch(threadId);
        return new Start(id, history);
    }

    @Override
    @Transactional
    public void append(String runId, Entry entry) {
        activeThread(runId);
        insert(runId, entry);
    }

    @Override
    @Transactional
    public void finish(String runId, Status status, String note, Entry finalEntry) {
        if (status == Status.RUNNING) throw new IllegalArgumentException("必须提交终态");
        String threadId = activeThread(runId);
        if (finalEntry != null) insert(runId, finalEntry);
        if (rows.finish(runId, status.name(), note) != 1) throw new IllegalStateException("运行已结束");
        rows.touch(threadId);
    }

    @Override
    public List<Summary> recent() {
        return rows.recent().stream().map(PostgresConversationStore::summary).toList();
    }

    @Override
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Optional<Snapshot> snapshot(String threadId) {
        return Optional.ofNullable(rows.session(threadId)).map(session -> new Snapshot(summary(session), readRuns(threadId)));
    }

    @Override
    @Transactional
    public void clear(String threadId) {
        if (rows.lockSession(threadId) == null) return;
        if (rows.active(threadId)) throw new Conflict();
        rows.clear(threadId);
    }

    @Override
    public void interruptActive() {
        // 单实例冷启动：上一个进程留下的活动 Run 不会自动重放。
        rows.interruptActive("服务重启，本轮已中断。");
    }

    private List<Run> readRuns(String threadId) {
        Map<String, List<Entry>> entries = new HashMap<>();
        for (MessageRow row : rows.messages(threadId)) {
            entries.computeIfAbsent(row.runId, key -> new ArrayList<>()).add(new Entry(row.messageSeq, row.role,
                    row.content, row.iteration, row.callsJson, row.assistantSeq, row.callId, row.toolName,
                    row.success, row.durationMs, row.partial));
        }
        return rows.runs(threadId).stream().map(row -> new Run(row.runId(), Status.valueOf(row.status()),
                row.note(), List.copyOf(entries.getOrDefault(row.runId(), List.of())))).toList();
    }

    private String activeThread(String runId) {
        String thread = rows.lockRun(runId);
        if (thread == null) throw new IllegalStateException("运行不存在或已结束");
        return thread;
    }

    private void insert(String runId, Entry entry) {
        MessageRow row = new MessageRow();
        row.id = UUID.randomUUID().toString();
        row.runId = runId;
        row.messageSeq = entry.seq();
        row.role = entry.role();
        row.content = entry.text();
        row.iteration = entry.iteration();
        row.callsJson = entry.callsJson();
        row.assistantSeq = entry.assistantSeq();
        row.callId = entry.callId();
        row.toolName = entry.toolName();
        row.success = entry.success();
        row.durationMs = entry.durationMs();
        row.partial = entry.partial();
        if (rows.insert(row) != 1) throw new IllegalStateException("消息未保存");
    }

    private static Summary summary(SessionRow row) {
        return new Summary(row.threadId(), row.title(), row.updatedAt());
    }
}
