package com.metricplatform.runtimeimpl.agent;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.metricplatform.runtimeimpl.persistence.ConversationStore.Entry;
import com.metricplatform.runtimeimpl.persistence.ConversationStore.Run;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import tools.jackson.databind.json.JsonMapper;

/** 以稳定的存储格式保留工具调用；恢复时只把完整配对送给模型。 */
public final class ConversationTranscript {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private ConversationTranscript() {}

    public record Call(String id, String name, String arguments) {}

    static String calls(AssistantMessage message) {
        if (!message.hasToolCalls()) return null;
        return JSON.writeValueAsString(message.getToolCalls().stream()
                .map(call -> new Call(call.id(), call.name(), call.arguments())).toArray(Call[]::new));
    }

    public static List<Call> calls(Entry entry) {
        return entry.callsJson() == null ? List.of() : List.of(JSON.readValue(entry.callsJson(), Call[].class));
    }

    static List<Message> replay(List<Run> runs) {
        List<Message> history = new ArrayList<>();
        for (Run run : runs) {
            List<Message> turn = new ArrayList<>();
            Map<Integer, Map<String, Entry>> results = new HashMap<>();
            for (Entry entry : run.entries()) {
                if ("tool".equals(entry.role())) {
                    results.computeIfAbsent(entry.assistantSeq(), key -> new HashMap<>()).put(entry.callId(), entry);
                }
            }
            for (Entry entry : run.entries()) {
                if ("user".equals(entry.role())) {
                    turn.add(new UserMessage(entry.text()));
                } else if ("assistant".equals(entry.role()) && !entry.partial()) {
                    List<Call> calls = calls(entry);
                    if (calls.isEmpty()) {
                        turn.add(new AssistantMessage(entry.text()));
                        continue;
                    }
                    Map<String, Entry> matched = results.getOrDefault(entry.seq(), Map.of());
                    if (calls.stream().anyMatch(call -> !matched.containsKey(call.id()))) continue;
                    turn.add(AssistantMessage.builder().content(entry.text()).toolCalls(calls.stream()
                            .map(call -> new AssistantMessage.ToolCall(call.id(), "function", call.name(), call.arguments()))
                            .toList()).build());
                    turn.add(ToolResponseMessage.builder().results(calls.stream().map(call -> {
                        Entry result = matched.get(call.id());
                        return new ToolResultPart(call.id(), call.name(), List.of(TextPart.of(result.text())),
                                !Boolean.TRUE.equals(result.success()), null, Map.of());
                    }).toList()).build());
                }
            }
            // 单独留下的提问和临时正文仍可在界面查看，但不把它们当作完整模型上下文。
            if (turn.size() > 1) history.addAll(turn);
        }
        return history;
    }
}
