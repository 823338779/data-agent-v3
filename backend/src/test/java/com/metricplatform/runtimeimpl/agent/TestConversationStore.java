package com.metricplatform.runtimeimpl.agent;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import com.metricplatform.runtimeimpl.persistence.ConversationStore;

/** 仅供运行时单元测试使用；数据库锁和事务另由 PostgreSQL 集成测试验证。 */
final class TestConversationStore implements ConversationStore {
    private final Map<String, List<Run>> sessions = new LinkedHashMap<>();

    @Override
    public synchronized Start begin(String threadId, String question) {
        List<Run> runs = sessions.computeIfAbsent(threadId, k -> new ArrayList<>());
        if (runs.stream().anyMatch(run -> run.status() == Status.RUNNING)) throw new Conflict();
        List<Run> history = List.copyOf(runs);
        String id = UUID.randomUUID().toString();
        runs.add(new Run(id, Status.RUNNING, null, new ArrayList<>(List.of(Entry.user(question)))));
        return new Start(id, history);
    }

    @Override
    public synchronized void append(String runId, Entry entry) {
        running(runId).entries().add(entry);
    }

    @Override
    public synchronized void finish(String runId, Status status, String note, Entry finalEntry) {
        Run run = running(runId);
        if (finalEntry != null) run.entries().add(finalEntry);
        sessions.values().stream().filter(runs -> runs.contains(run)).findFirst().ifPresent(runs ->
                runs.set(runs.indexOf(run), new Run(run.id(), status, note, List.copyOf(run.entries()))));
        notifyAll();
    }

    synchronized void awaitEnd(String threadId) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (sessions.get(threadId).stream().anyMatch(r -> r.status() == Status.RUNNING)) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) throw new AssertionError("Run 未结束");
            wait(Math.max(1, Duration.ofNanos(remaining).toMillis()));
        }
    }

    private Run running(String id) {
        return sessions.values().stream().flatMap(List::stream)
                .filter(run -> run.id().equals(id) && run.status() == Status.RUNNING).findFirst().orElseThrow();
    }

    @Override public synchronized void clear(String threadId) { sessions.remove(threadId); }
    @Override public List<Summary> recent() { throw new UnsupportedOperationException(); }
    @Override public Optional<Snapshot> snapshot(String threadId) { throw new UnsupportedOperationException(); }
    @Override public void interruptActive() { throw new UnsupportedOperationException(); }
}
