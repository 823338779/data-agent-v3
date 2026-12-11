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
    /** 匹配节点指令模板中的单层 {fieldName} 占位符，忽略双大括号转义。 */
    private static final Pattern STATE_FIELD = Pattern.compile("(?<!\\{)\\{([a-zA-Z_][a-zA-Z0-9_]*)\\}(?!\\})");
    /** 进入本次节点访问时的原始不可变快照。 */
    private final WorkflowSnapshot snapshot;
    /** 节点内可读写的业务数据副本，仅在节点完成或暂停时由驱动器落盘。 */
    private final Map<String, Object> businessData;
    /** 当前 Run 的瞬态工具上下文（如账号、环境），不持久化进快照。 */
    private final Map<String, Object> toolContext;
    /** 为图内 ReactAgent 节点创建子循环执行器的工厂。 */
    private final Function<ReactAgent, ReactNodeRunner> reactRunnerFactory;
    /** 当前节点内正在进行的 ReAct 子循环帧状态（暂停恢复时复用）。 */
    private WorkflowReactState activeReactState;
    /** 当前节点尚未被用户回答的待答问题。 */
    private PendingQuestion pendingQuestion;
    /** 本次恢复传入的用户答复，消费后立即清零。 */
    private WorkflowUserAnswer answer;

    /** 基于工作流快照构造单次节点访问的可变上下文。 */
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

    /** 返回当前节点访问可修改的业务数据 Map。 */
    public Map<String, Object> businessData() { return businessData; }
    /** 仅在当前 Run 内有效，不进入工作流快照。 */
    public Map<String, Object> toolContext() { return toolContext; }
    /** 返回当前待答问题（如有）。 */
    public PendingQuestion pendingQuestion() { return pendingQuestion; }

    /** 在普通代码节点中向人工提问：无答复时抛暂停信号交回驱动器，有答复时校验并消费答复后返回。 */
    public WorkflowUserAnswer askHuman(PendingQuestion newQuestion) {
        // 恢复时用原问题，不重新生成问题 ID 或重新展示一份不同的审阅内容。
        if (pendingQuestion == null) pendingQuestion = newQuestion;
        // 若带有答复则校验其是否匹配当前待答问题。
        requireReply();
        // 尚无用户答复时抛出轻量暂停信号，驱动器将保存当前等待快照。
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
        // 首次进入该节点时按业务数据渲染指令模板，并初始化空的节点 ReAct 帧。
        if (activeReactState == null) {
            input = STATE_FIELD.matcher(agent.nodeInstructionTemplate()).replaceAll(field ->
                    Matcher.quoteReplacement(Objects.toString(businessData.get(field.group(1)), "")));
            activeReactState = new WorkflowReactState(snapshot.nodeVisitId(), agent.agentName(), List.of(), 0, null);
        }
        // 返工重访同一节点不复用上次访问的模型消息或轮次。
        if (!activeReactState.nodeVisitId().equals(snapshot.nodeVisitId()) || !activeReactState.agentName().equals(agent.agentName())) {
            throw new IllegalStateException("活动 ReAct 与当前访问不匹配");
        }
        // 若此前该节点内因 ask_user 暂停，则恢复前必须已有匹配的用户答复。
        if (pendingQuestion != null) {
            requireReply();
            if (answer == null) throw new WorkflowPausedException();
        }
        // 把模型帧和当前答复交给节点 Agent；这里不解释工具批次。
        ReactNodeOutcome result = reactRunnerFactory.apply(agent).run(activeReactState, pendingQuestion, answer, input);
        // 答复已交给子循环消费，清空本地引用避免重复使用。
        answer = null;
        activeReactState = result.activeReactState();
        // 子循环若再次发起 ask_user，记录新的待答问题并抛暂停信号交回驱动器。
        if (result.pendingQuestion() != null) {
            pendingQuestion = result.pendingQuestion();
            throw new WorkflowPausedException();
        }
        pendingQuestion = null;
        // 节点只有在 ReAct 完成时才写业务输出，暂停不会覆盖上一版输出。
        businessData.put(agent.outputDataKey(), result.answerText());
    }

    /** 校验传入答复的 questionId 是否与当前待答问题一致。 */
    private void requireReply() {
        if (answer != null && !pendingQuestion.matches(answer.questionReply())) throw new IllegalStateException("答复与待答问题不匹配");
    }

    /** 构造节点暂停时的等待快照，保留当前访问标识、ReAct 帧与待答问题，清空已消费的答复。 */
    WorkflowSnapshot waiting() {
        // 待答快照仍指向当前访问，已经消费的答复不能随快照再次交付。
        return new WorkflowSnapshot(snapshot.workflowName(), snapshot.definitionVersion(), snapshot.nodeId(),
                snapshot.nodeVisitId(), businessData, activeReactState, pendingQuestion, null);
    }

    /** 无堆栈开销的内部控制信号异常，用于在节点暂停时立即将控制权交还 WorkflowDriver。 */
    static final class WorkflowPausedException extends RuntimeException {
        /** 关闭堆栈收集与异常抑制，仅作轻量控制流跳转使用。 */
        WorkflowPausedException() { super(null, null, false, false); }
    }

    /** 在工作流节点内部驱动一次 ReAct 子循环的执行契约。 */
    public interface ReactNodeRunner {
        /** 执行或恢复当前节点的 ReAct 帧，返回最终文本产出或新的待答暂停状态。 */
        ReactNodeOutcome run(WorkflowReactState activeReactState, PendingQuestion pendingQuestion, WorkflowUserAnswer answer, String input);
    }

    /** 节点内 ReAct 子循环的返回结果：完成时含 answerText，暂停时含 activeReactState 与 pendingQuestion。 */
    public record ReactNodeOutcome(String answerText, WorkflowReactState activeReactState, PendingQuestion pendingQuestion) {}
}
