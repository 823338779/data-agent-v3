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
    private WorkflowReactState frame;
    private PendingQuestion pending;
    private WorkflowUserAnswer answer;

    NodeContext(WorkflowSnapshot snapshot, Map<String, Object> toolContext, Function<ReactAgent, ReactRunner> runners) {
        this.snapshot = snapshot;
        this.toolContext = toolContext;
        this.runners = runners;
        // 节点只改自己的工作副本；驱动器决定何时把变化提交为快照。
        data = ConversationTranscript.copyValues(snapshot.businessData());
        frame = snapshot.activeReactState();
        pending = snapshot.pendingQuestion();
        answer = snapshot.answer();
    }

    public Map<String, Object> data() { return data; }
    /** 仅在当前 Run 内有效，不进入工作流快照。 */
    public Map<String, Object> toolContext() { return toolContext; }
    public PendingQuestion pending() { return pending; }

    public WorkflowUserAnswer askHuman(PendingQuestion question) {
        // 恢复时用原问题，不重新生成问题 ID 或重新展示一份不同的审阅内容。
        if (pending == null) pending = question;
        requireReply();
        if (answer == null) throw new Paused();
        // 消费答复后立即清掉当前问题，后面的等待必须创建新的问题。
        WorkflowUserAnswer result = answer;
        pending = null;
        answer = null;
        return result;
    }

    /** 首次进入节点时展开用户指令，恢复时沿用已保存的消息。 */
    public void runReact(ReactAgent agent) {
        String input = null;
        if (frame == null) {
            input = STATE_FIELD.matcher(agent.instruction()).replaceAll(field ->
                    Matcher.quoteReplacement(Objects.toString(data.get(field.group(1)), "")));
            frame = new WorkflowReactState(snapshot.nodeVisitId(), agent.name(), List.of(), 0, null);
        }
        // 返工重访同一节点不复用上次访问的模型消息或轮次。
        if (!frame.nodeVisitId().equals(snapshot.nodeVisitId()) || !frame.agentName().equals(agent.name())) {
            throw new IllegalStateException("活动 ReAct 与当前访问不匹配");
        }
        if (pending != null) {
            requireReply();
            if (answer == null) throw new Paused();
        }
        // 把模型帧和当前答复交给节点 Agent；这里不解释工具批次。
        ReactResult result = runners.apply(agent).run(frame, pending, answer, input);
        answer = null;
        frame = result.frame();
        if (result.question() != null) {
            pending = result.question();
            throw new Paused();
        }
        pending = null;
        // 节点只有在 ReAct 完成时才写业务输出，暂停不会覆盖上一版输出。
        data.put(agent.outputKey(), result.text());
    }

    private void requireReply() {
        if (answer != null && !pending.matches(answer.questionReply())) throw new IllegalStateException("答复与待答问题不匹配");
    }

    WorkflowSnapshot waiting() {
        // 待答快照仍指向当前访问，已经消费的答复不能随快照再次交付。
        return new WorkflowSnapshot(snapshot.workflowName(), snapshot.definitionVersion(), snapshot.nodeId(),
                snapshot.nodeVisitId(), data, frame, pending, null);
    }

    static final class Paused extends RuntimeException {
        Paused() { super(null, null, false, false); }
    }

    public interface ReactRunner {
        ReactResult run(WorkflowReactState frame, PendingQuestion pending, WorkflowUserAnswer answer, String input);
    }

    public record ReactResult(String text, WorkflowReactState frame, PendingQuestion question) {}
}
