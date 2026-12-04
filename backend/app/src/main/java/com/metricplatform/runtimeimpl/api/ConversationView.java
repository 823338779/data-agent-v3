package com.metricplatform.runtimeimpl.api;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.metricplatform.runtimeimpl.agent.AgentToolCall;
import com.metricplatform.runtimeimpl.agent.ConversationTranscript;
import com.metricplatform.runtimeimpl.persistence.ConversationStore.Entry;
import com.metricplatform.runtimeimpl.persistence.ConversationStore.Run;
import com.metricplatform.runtimeimpl.persistence.ConversationStore.Snapshot;
import com.metricplatform.runtimeimpl.persistence.ConversationStore.Status;

/** 将持久化历史投影为现有聊天界面的正文和工具卡，不暴露存储字段。 */
public record ConversationView(String id, String title, List<Message> messages) {
    public record Message(String id, String role, String content, List<Part> parts, String state,
            String phase, String note) {}
    public record Part(String kind, int iteration, String text, AgentToolCall tool, String state) {}

    static ConversationView from(Snapshot snapshot) {
        List<Message> messages = new ArrayList<>();
        for (Run run : snapshot.runs()) {
            List<Part> parts = new ArrayList<>();
            Map<Integer, Map<String, Entry>> toolResults = new HashMap<>();
            for (Entry entry : run.entries()) {
                if ("tool".equals(entry.role())) {
                    toolResults.computeIfAbsent(entry.assistantSeq(), key -> new HashMap<>()).put(entry.callId(), entry);
                }
            }
            for (Entry entry : run.entries()) {
                if ("user".equals(entry.role())) {
                    messages.add(new Message(run.id() + ":user", "user", entry.text(), null, null, null, null));
                } else if ("assistant".equals(entry.role())) {
                    if (!entry.text().isEmpty()) parts.add(new Part("text", entry.iteration(), entry.text(), null, null));
                    var results = toolResults.getOrDefault(entry.seq(), Map.of());
                    for (var call : ConversationTranscript.calls(entry)) {
                        Entry result = results.get(call.id());
                        String state = result != null ? Boolean.TRUE.equals(result.success()) ? "success" : "error"
                                : run.status() == Status.RUNNING ? "pending" : "unknown";
                        AgentToolCall tool = new AgentToolCall(call.id(), call.name(), call.arguments(),
                                result == null ? null : result.text(), result != null && !Boolean.TRUE.equals(result.success()),
                                result == null ? null : result.durationMs());
                        parts.add(new Part("tool", entry.iteration(), null, tool, state));
                    }
                }
            }
            String state = switch (run.status()) {
                case RUNNING -> "streaming";
                case COMPLETED -> "completed";
                case FAILED -> "failed";
                case CANCELLED, INTERRUPTED -> "stopped";
                case ITERATION_LIMIT -> "limit";
            };
            String phase = parts.stream().anyMatch(part -> "pending".equals(part.state())) ? "tool" : "model";
            messages.add(new Message(run.id() + ":assistant", "assistant", null, parts, state, phase, run.note()));
        }
        return new ConversationView(snapshot.session().threadId(), snapshot.session().title(), messages);
    }
}
