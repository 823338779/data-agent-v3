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
public final class WorkflowNodeContext {
    private static final Pattern STATE_FIELD = Pattern.compile("(?<!\\{)\\{([a-zA-Z_][a-zA-Z0-9_]*)\\}(?!\\})");
    private final WorkflowSnapshot snapshot;
    private final Map<String, Object> businessData;
    private final Map<String, Object> toolContext;
    private final Function<ReactAgent, ReactNodeRunner> reactRunnerFactory;
    private WorkflowReactState activeReactState;
    private PendingQuestion pendingQuestion;
    private WorkflowUserAnswer answer;

    WorkflowNodeContext(WorkflowSnapshot snapshot, Map<String, Object> toolContext, Function<ReactAgent, ReactNodeRunner> reactRunnerFactory) {
        this.snapshot = snapshot;
        this.toolContext = toolContext;
        this.reactRunnerFactory = reactRunnerFactory;
        // 节点只改自己的工作副本；驱动器决定何时把变化提交为快照。
        businessData = ConversationTranscript.copyValues(snapshot.businessData());
        activeReactState = snapshot.activeReactState();
        pendingQuestion = snapshot.pendingQuestion();
        answer = snapshot.answer();
    }

    public Map<String, Object> businessData() { return businessData; }
    /** 仅在当前 Run 内有效，不进入工作流快照。 */
    public Map<String, Object> toolContext() { return toolContext; }
    public PendingQuestion pendingQuestion() { return pendingQuestion; }

    public WorkflowUserAnswer askHuman(PendingQuestion pendingQuestion) {
        // 恢复时用原问题，不重新生成问题 ID 或重新展示一份不同的审阅内容。
        if (pendingQuestion == null) pendingQuestion = pendingQuestion;
        requireReply();
        if (answer == null) throw new WorkflowPausedException();
        // 消费答复后立即清掉当前问题，后面的等待必须创建新的问题。
        WorkflowUserAnswer result = answer;
        pendingQuestion = null;
        answer = null;
        return result;
    }

    /** 首次进入节点时展开用户指令，恢复时沿用已保存的消息。 */
    public void runReact(ReactAgent agent) {
        String input = null;
        if (activeReactState == null) {
            input = STATE_FIELD.matcher(agent.nodeInstructionTemplate()).replaceAll(field ->
                    Matcher.quoteReplacement(Objects.toString(businessData.get(field.group(1)), "")));
            activeReactState = new WorkflowReactState(snapshot.nodeVisitId(), agent.agentName(), List.of(), 0, null);
        }
        // 返工重访同一节点不复用上次访问的模型消息或轮次。
        if (!activeReactState.nodeVisitId().equals(snapshot.nodeVisitId()) || !activeReactState.agentName().equals(agent.agentName())) {
            throw new IllegalStateException("活动 ReAct 与当前访问不匹配");
        }
        if (pendingQuestion != null) {
            requireReply();
            if (answer == null) throw new WorkflowPausedException();
        }
        // 把模型帧和当前答复交给节点 Agent；这里不解释工具批次。
        ReactNodeOutcome result = reactRunnerFactory.apply(agent).run(activeReactState, pendingQuestion, answer, input);
        answer = null;
        activeReactState = result.activeReactState();
        if (result.pendingQuestion() != null) {
            pendingQuestion = result.pendingQuestion();
            throw new WorkflowPausedException();
        }
        pendingQuestion = null;
        // 节点只有在 ReAct 完成时才写业务输出，暂停不会覆盖上一版输出。
        businessData.put(agent.outputDataKey(), result.answerText());
    }

    private void requireReply() {
        if (answer != null && !pendingQuestion.matches(answer.questionReply())) throw new IllegalStateException("答复与待答问题不匹配");
    }

    WorkflowSnapshot waiting() {
        // 待答快照仍指向当前访问，已经消费的答复不能随快照再次交付。
        return new WorkflowSnapshot(snapshot.workflowName(), snapshot.definitionVersion(), snapshot.nodeId(),
                snapshot.nodeVisitId(), businessData, activeReactState, pendingQuestion, null);
    }

    static final class WorkflowPausedException extends RuntimeException {
        WorkflowPausedException() { super(null, null, false, false); }
    }

    public interface ReactNodeRunner {
        ReactNodeOutcome run(WorkflowReactState activeReactState, PendingQuestion pendingQuestion, WorkflowUserAnswer answer, String input);
    }

    public record ReactNodeOutcome(String answerText, WorkflowReactState activeReactState, PendingQuestion pendingQuestion) {}
}
