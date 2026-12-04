package com.metricplatform.runtimeimpl.persistence;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** 实例内的会话存储。复用同一实例可续聊，新实例从空历史开始。 */
public final class MemorySaver implements ConversationStore {
    private static final int RECENT_LIMIT = 50;

    private final Map<String, Session> sessions = new HashMap<>();
    private final Map<String, Session> activeRuns = new HashMap<>();

    @Override
    public synchronized Start begin(String threadId, String question) {
        Session session = sessions.computeIfAbsent(threadId, id -> new Session(id, Summary.titleFrom(question)));
        if (session.active != null) throw new Conflict();
        String id = UUID.randomUUID().toString();
        session.active = new Run(id, Status.RUNNING, null, new ArrayList<>(List.of(Entry.user(question))));
        session.updatedAt = Instant.now();
        activeRuns.put(id, session);
        return new Start(id, List.copyOf(session.history));
    }

    @Override
    public synchronized void append(String runId, Entry entry) {
        activeSession(runId).active.entries().add(Objects.requireNonNull(entry));
    }

    @Override
    public synchronized void finish(String runId, Status status, String note, Entry finalEntry) {
        if (status == null || status == Status.RUNNING) throw new IllegalArgumentException("必须提交终态");
        Session session = activeSession(runId);
        List<Entry> entries = session.active.entries();
        if (finalEntry != null) entries.add(finalEntry);
        session.history.add(new Run(runId, status, note, List.copyOf(entries)));
        session.active = null;
        session.updatedAt = Instant.now();
        activeRuns.remove(runId);
    }

    @Override
    public synchronized List<Summary> recent() {
        return sessions.values().stream().map(Session::summary)
                .sorted(Comparator.comparing(Summary::updatedAt).reversed().thenComparing(Summary::threadId))
                .limit(RECENT_LIMIT).toList();
    }

    @Override
    public synchronized Optional<Snapshot> snapshot(String threadId) {
        Session session = sessions.get(threadId);
        if (session == null) return Optional.empty();
        List<Run> runs = new ArrayList<>(session.history);
        Run active = session.active;
        if (active != null) {
            runs.add(new Run(active.id(), active.status(), active.note(), List.copyOf(active.entries())));
        }
        return Optional.of(new Snapshot(session.summary(), List.copyOf(runs)));
    }

    @Override
    public synchronized void clear(String threadId) {
        Session session = sessions.get(threadId);
        if (session != null && session.active != null) throw new Conflict();
        sessions.remove(threadId);
    }

    @Override
    public synchronized void interruptActive() {
        for (String runId : List.copyOf(activeRuns.keySet())) {
            finish(runId, Status.INTERRUPTED, Run.RESTART_NOTE, null);
        }
    }

    private Session activeSession(String runId) {
        Session session = activeRuns.get(runId);
        if (session == null) throw new IllegalStateException("运行不存在或已结束");
        return session;
    }

    private static final class Session {
        private final String threadId;
        private final String title;
        private final List<Run> history = new ArrayList<>();
        private Instant updatedAt;
        private Run active;

        Session(String threadId, String title) {
            this.threadId = threadId;
            this.title = title;
        }

        Summary summary() {
            return new Summary(threadId, title, updatedAt);
        }
    }
}
