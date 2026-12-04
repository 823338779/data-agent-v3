package com.metricplatform.runtimeimpl.agent;

import com.metricplatform.runtimeimpl.persistence.ConversationStore;
import com.metricplatform.runtimeimpl.persistence.ConversationStore.Entry;
import com.metricplatform.runtimeimpl.persistence.ConversationStore.Status;
import org.springframework.ai.chat.messages.AssistantMessage;

/** 一次 Run 的持久化位置与尚未封口的可见正文；不存逐字事件。 */
final class RunJournal {
    private final ConversationStore store;
    private final String runId;
    // 模型回调可能运行在网络线程；取消后的终态由运行线程提交。
    private final StringBuffer partial = new StringBuffer();
    private int next = 1;
    private int iteration;

    RunJournal(ConversationStore store, String runId) {
        this.store = store;
        this.runId = runId;
    }

    int nextIteration() {
        return ++iteration;
    }

    int iteration() {
        return iteration;
    }

    void delta(String text) {
        partial.append(text);
    }

    int assistant(AssistantMessage message) {
        int seq = next;
        store.append(runId, entry(message));
        next++;
        partial.setLength(0);
        return seq;
    }

    void tool(int assistantSeq, AgentToolCall result) {
        // 工具可能已返回但请求线程被取消，先保存真实回执再恢复中断标记。
        boolean interrupted = Thread.interrupted();
        try {
            store.append(runId, Entry.tool(next, iteration, assistantSeq, result.id(), result.name(),
                    result.result(), !result.error(), result.durationMs()));
            next++;
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    void finish(Status status, String note, AssistantMessage answer) {
        boolean interrupted = Thread.interrupted();
        try {
            Entry last = answer != null ? entry(answer) : partial.isEmpty() ? null
                    : Entry.assistant(next, iteration, partial.toString(), null, true);
            store.finish(runId, status, note, last);
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    private Entry entry(AssistantMessage message) {
        return Entry.assistant(next, iteration, message.getText(), ConversationTranscript.calls(message), false);
    }
}
