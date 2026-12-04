package com.metricplatform.runtimeimpl.persistence;

import java.time.Instant;
import java.util.List;

/** 保留既有存储实现及其消息、快照类型的公共入口。 */
public interface ConversationStore extends Saver {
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

    record Summary(String threadId, String title, Instant updatedAt) {
        public static String titleFrom(String question) {
            String title = question.strip().replaceAll("\\s+", " ");
            int end = title.offsetByCodePoints(0, Math.min(title.codePointCount(0, title.length()), 28));
            return title.substring(0, end);
        }
    }
    record Run(String id, Status status, String note, List<Entry> entries) {
        public static final String RESTART_NOTE = "服务重启，本轮已中断。";
    }
    record Snapshot(Summary session, List<Run> runs) {}
    record Start(String id, List<Run> history) {}

    final class Conflict extends RuntimeException {
        public Conflict() {
            super("该会话正在运行，请等本轮结束。");
        }
    }
}
