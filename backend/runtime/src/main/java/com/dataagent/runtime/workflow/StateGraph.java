package com.dataagent.runtime.workflow;

import com.dataagent.model.workflow.PendingQuestion;
import com.dataagent.model.workflow.WorkflowFeedback;

import com.dataagent.runtime.helper.ConversationTranscript;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import org.springframework.ai.chat.messages.Message;

/** 节点返回本步状态更新，边从更新后的状态选择下一节点。 */
public final class StateGraph {
    public static final String START = "__start__";
    public static final String END = "__end__";
    private final Map<String, Function<Map<String, Object>, Map<String, Object>>> nodes = new HashMap<>();
    private final Map<String, Function<Map<String, Object>, String>> edges = new HashMap<>();

    public StateGraph addNode(String id, Function<Map<String, Object>, Map<String, Object>> action) {
        nodes.put(id, action);
        return this;
    }

    /** 首次进入时构造提示；恢复时沿用子检查点。完成工具的原始 JSON 写入 outputKey。 */
    public StateGraph addNode(String id, ChildAgent agent, Function<Map<String, Object>, List<Message>> prompt,
            String outputKey) {
        return addNode(id, state -> {
            List<Message> initial = state.containsKey("child") ? List.of() : prompt.apply(state);
            ChildAgent.Result result = agent.run(id, initial, state, List.of());
            return result.waiting().isEmpty() ? Map.of(outputKey, result.arguments()) : result.waiting();
        });
    }

    public StateGraph addEdge(String from, String to) {
        edges.put(from, state -> to);
        return this;
    }

    public StateGraph addConditionalEdges(String from, Function<Map<String, Object>, String> condition,
            Map<String, String> destinations) {
        var routes = Map.copyOf(destinations);
        edges.put(from, state -> routes.get(condition.apply(state)));
        return this;
    }

    public CompiledGraph compile() {
        if (!edges.containsKey(START)) throw new IllegalStateException("需要从 START 声明图入口");
        return compile(START);
    }

    public CompiledGraph compile(String entry, String... interruptBefore) {
        return new CompiledGraph(entry, Map.copyOf(nodes), Map.copyOf(edges), Set.of(interruptBefore));
    }

    public record Checkpoint(String nextNode, Map<String, Object> state) {
        public Checkpoint {
            state = Map.copyOf(ConversationTranscript.copyValues(state));
        }

        public Checkpoint updateState(Map<String, Object> feedback) {
            Map<String, Object> updated = new HashMap<>(state);
            updated.putAll(feedback);
            return new Checkpoint(nextNode, updated);
        }

        public Checkpoint withReply(WorkflowFeedback feedback, String text, Instant receivedAt) {
            PendingQuestion pending = PendingQuestion.fromWorkflow(state);
            if (END.equals(nextNode) || (pending == null ? feedback != null : !pending.matches(feedback))) {
                throw new StaleWorkflowFeedbackException();
            }
            Map<String, Object> reply = new HashMap<>();
            reply.put("userReply", text);
            reply.put("receivedAt", receivedAt.toString());
            if (feedback != null) {
                reply.put("interruptionId", feedback.interruptionId());
                reply.put("toolCallId", feedback.toolCallId());
                if (feedback.decisions() != null) reply.put("reviewDecisions", List.copyOf(feedback.decisions()));
            }
            return updateState(reply);
        }

        public static Checkpoint restore(Map<String, Object> saved) {
            var state = new HashMap<>(saved);
            return new Checkpoint((String) state.remove("nextNode"), state);
        }

        public Map<String, Object> snapshot() {
            var saved = new HashMap<>(state);
            saved.put("nextNode", nextNode);
            return saved;
        }
    }

    public static final class CompiledGraph {
        private final String entry;
        private final Map<String, Function<Map<String, Object>, Map<String, Object>>> nodes;
        private final Map<String, Function<Map<String, Object>, String>> edges;
        private final Set<String> interruptBefore;

        private CompiledGraph(String entry, Map<String, Function<Map<String, Object>, Map<String, Object>>> nodes,
                Map<String, Function<Map<String, Object>, String>> edges, Set<String> interruptBefore) {
            this.entry = entry;
            this.nodes = nodes;
            this.edges = edges;
            this.interruptBefore = interruptBefore;
        }

        public Checkpoint invoke(Map<String, Object> input) {
            String first = START.equals(entry) ? edges.get(START).apply(Map.copyOf(input)) : entry;
            return execute(new Checkpoint(first, input), false);
        }

        public Checkpoint resume(Checkpoint checkpoint) {
            if (checkpoint.state().containsKey("pendingQuestion") && !checkpoint.state().containsKey("userReply")) {
                return checkpoint;
            }
            return execute(checkpoint, true);
        }

        private Checkpoint execute(Checkpoint checkpoint, boolean resume) {
            String node = checkpoint.nextNode();
            Map<String, Object> state = ConversationTranscript.copyValues(checkpoint.state());
            while (!END.equals(node)) {
                if (!resume && interruptBefore.contains(node)) break;
                // 恢复放行当前断点一次；沿边回到同一节点时再次暂停。
                resume = false;
                var update = nodes.get(node).apply(Map.copyOf(state));
                state.remove("child");
                state.remove("childRef");
                state.remove("pendingQuestion");
                state.putAll(update);
                state.remove("reviewDecisions");
                if (state.containsKey("pendingQuestion")) {
                    state.keySet().removeAll(List.of("interruptionId", "toolCallId", "userReply", "receivedAt"));
                    break;
                }
                node = edges.get(node).apply(Map.copyOf(state));
            }
            return new Checkpoint(node, state);
        }
    }
}
