package com.dataagent.runtime.workflow;

import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.model.workflow.WorkflowSnapshot.*;
import com.dataagent.runtime.helper.ConversationTranscript;
import com.dataagent.runtime.agent.ReactAgent;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 节点内只保留当前访问的工作副本；暂停会把控制交回驱动器。 */
public final class NodeContext {
    private static final Pattern STATE_FIELD = Pattern.compile("(?<!\\{)\\{([a-zA-Z_][a-zA-Z0-9_]*)\\}(?!\\})");
    private final WorkflowSnapshot snapshot;
    private final Map<String, Object> data;
    private final Map<String, Object> toolContext;
    private final Function<ReactAgent, ReactRunner> runners;
    private ReactFrame frame;
    private Pending pending;
    private Answer answer;

    NodeContext(WorkflowSnapshot snapshot, Map<String, Object> toolContext, Function<ReactAgent, ReactRunner> runners) {
        this.snapshot = snapshot;
        this.toolContext = toolContext;
        this.runners = runners;
        data = ConversationTranscript.copyValues(snapshot.data());
        frame = snapshot.activeReact();
        pending = snapshot.pending();
        answer = snapshot.answer();
    }

    public Map<String, Object> data() { return data; }
    /** 仅在当前 Run 内有效，不进入工作流快照。 */
    public Map<String, Object> toolContext() { return toolContext; }
    public Pending pending() { return pending; }

    public Answer askHuman(String key, PendingQuestion question) {
        return askHuman(WaitKind.NODE_INPUT, key, question);
    }

    public Answer askHuman(WaitKind kind, String key, PendingQuestion question) {
        if (pending == null) pending = new Pending(kind, key, question);
        requireTarget(kind, key);
        if (answer == null) throw new Paused();
        Answer result = answer;
        pending = null;
        answer = null;
        return result;
    }

    /** 首次进入节点时展开用户指令，恢复时沿用已保存的消息。 */
    public void runReact(ReactAgent agent, String agentName, String systemPrompt, String instruction, String outputKey) {
        String input = null;
        if (frame == null) {
            input = STATE_FIELD.matcher(instruction).replaceAll(field ->
                    Matcher.quoteReplacement(Objects.toString(data.get(field.group(1)), "")));
            frame = new ReactFrame(snapshot.visitId(), agentName, List.of(), 0);
        }
        if (!frame.visitId().equals(snapshot.visitId()) || !frame.agentName().equals(agentName)) {
            throw new IllegalStateException("活动 ReAct 与当前访问不匹配");
        }
        if (pending != null) {
            requireTarget(WaitKind.REACT_TOOL, agentName);
            if (answer == null) throw new Paused();
        }
        ReactResult result = runners.apply(agent).run(frame, pending, answer, input, systemPrompt);
        answer = null;
        frame = result.frame();
        if (result.question() != null) {
            pending = new Pending(WaitKind.REACT_TOOL, agentName, result.question());
            throw new Paused();
        }
        pending = null;
        data.put(outputKey, result.text());
    }

    private void requireTarget(WaitKind kind, String key) {
        if (pending.kind() != kind || !pending.key().equals(key)) throw new IllegalStateException("等待目标与节点不匹配");
        if (answer != null && !pending.question().matches(answer.feedback())) throw new IllegalStateException("答复与等待目标不匹配");
    }

    WorkflowSnapshot waiting() {
        return new WorkflowSnapshot(snapshot.definition(), snapshot.definitionVersion(), snapshot.node(),
                snapshot.visitId(), data, frame, pending, null);
    }

    static final class Paused extends RuntimeException {
        Paused() { super(null, null, false, false); }
    }

    public interface ReactRunner {
        ReactResult run(ReactFrame frame, Pending pending, Answer answer, String input, String instructions);
    }

    public record ReactResult(String text, ReactFrame frame, PendingQuestion question) {}
}
