package com.metricplatform.runtimeimpl.persistence;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/** 框架无关的对话存储契约；不接收 Spring AI 对象或浏览器事件。 */
public interface ConversationStore {
    enum Status { RUNNING, COMPLETED, FAILED, CANCELLED, ITERATION_LIMIT, INTERRUPTED }

    /** 助手请求放 callsJson，工具回执用助手序号与调用 ID 关联。 */
    record Entry(int seq, String role, String text, int iteration, String callsJson, Integer assistantSeq,
            String callId, String toolName, Boolean success, Long durationMs, boolean partial) {
        public static Entry user(String text) {
            return new Entry(0, "user", text, 0, null, null, null, null, null, null, false);
        }

        public static Entry assistant(int seq, int iteration, String text, String calls, boolean partial) {
            return new Entry(seq, "assistant", text, iteration, calls, null, null, null, null, null, partial);
        }

        public static Entry tool(int seq, int iteration, int assistantSeq, String callId, String name, String result,
                boolean success, long durationMs) {
            return new Entry(seq, "tool", result, iteration, null, assistantSeq, callId, name, success, durationMs, false);
        }
    }

    record Summary(String threadId, String title, Instant updatedAt) {}
    record Run(String id, Status status, String note, List<Entry> entries) {}
    record Snapshot(Summary session, List<Run> runs) {}
    record Start(String id, List<Run> history) {}

    Start begin(String threadId, String question);
    void append(String runId, Entry entry);
    void finish(String runId, Status status, String note, Entry finalEntry);
    List<Summary> recent();
    Optional<Snapshot> snapshot(String threadId);
    void clear(String threadId);
    void interruptActive();

    final class Conflict extends RuntimeException {
        public Conflict() {
            super("该会话正在运行，请等本轮结束。");
        }
    }
}
