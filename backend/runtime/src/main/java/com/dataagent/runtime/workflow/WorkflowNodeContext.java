package com.dataagent.runtime.workflow;

import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.exception.WorkflowPausedException;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.model.workflow.WorkflowSnapshot.*;
import com.dataagent.runtime.helper.ConversationTranscript;
import java.util.Map;

import lombok.Data;
import lombok.Getter;
import lombok.experimental.Accessors;

/** 节点内只保留当前访问的工作副本；暂停会把控制交回驱动器。 */
@Data
public final class WorkflowNodeContext {
    /** 进入本次节点访问时的原始不可变快照。 */
    private final WorkflowSnapshot snapshot;
    /** 节点内可读写的业务数据副本，仅在节点完成或暂停时由驱动器落盘。 */
    @Getter
    @Accessors(fluent = true)
    private final Map<String, Object> businessData;
    /** 当前 Run 的瞬态工具上下文（如账号、环境），不持久化进快照。 */
    @Getter
    @Accessors(fluent = true)
    private final Map<String, Object> toolContext;
    /** 当前节点内正在进行的 ReAct 子循环帧状态（暂停恢复时复用）。 */
    @Getter
    private WorkflowReactState activeReactState;
    /** 当前节点尚未被用户回答的待答问题。 */
    @Getter
    @Accessors(fluent = true)
    private PendingQuestion pendingQuestion;
    /** 本次恢复传入的用户答复，消费后立即清零。 */
    private WorkflowUserAnswer answer;

    /** 基于工作流快照构造单次节点访问的可变上下文。 */
    WorkflowNodeContext(WorkflowSnapshot snapshot, Map<String, Object> toolContext) {
        this.snapshot = snapshot;
        this.toolContext = toolContext;
        // 节点只改自己的工作副本；驱动器决定何时把变化提交为快照。
        businessData = ConversationTranscript.copyValues(snapshot.businessData());
        activeReactState = snapshot.activeReactState();
        pendingQuestion = snapshot.pendingQuestion();
        answer = snapshot.answer();
    }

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

    /** 当前节点访问的唯一标识，用于识别返工重访。 */
    String nodeVisitId() {
        return snapshot.nodeVisitId();
    }

    /** 若当前处于待答暂停态，校验并消费用户答复；否则返回 null。 */
    WorkflowUserAnswer consumeAnswerIfWaiting() {
        if (pendingQuestion != null) {
            requireReply();
            if (answer == null) throw new WorkflowPausedException();
        }
        WorkflowUserAnswer currentAnswer = answer;
        answer = null;
        return currentAnswer;
    }

    /** 应用 ReAct 子循环的执行结果：暂停时记录待答问题并交回驱动器，完成时写入业务输出键。 */
    void applyReactOutcome(ReactNodeOutcome result, String outputDataKey) {
        activeReactState = result.activeReactState();
        // 子循环若再次发起 ask_user，记录新的待答问题并抛暂停信号交回驱动器。
        if (result.pendingQuestion() != null) {
            pendingQuestion = result.pendingQuestion();
            throw new WorkflowPausedException();
        }
        pendingQuestion = null;
        // 节点只有在 ReAct 完成时才写业务输出，暂停不会覆盖上一版输出。
        businessData.put(outputDataKey, result.answerText());
    }

    /** 校验传入答复是否满足当前待答问题的匹配与约束条件。 */
    private void requireReply() {
        if (answer != null && !pendingQuestion.accepts(answer.questionReply(), answer.answerText())) {
            throw new IllegalStateException("答复与待答问题不匹配");
        }
    }

    /** 构造节点暂停时的等待快照，保留当前访问标识、ReAct 帧与待答问题，清空已消费的答复。 */
    WorkflowSnapshot waiting() {
        // 待答快照仍指向当前访问，已经消费的答复不能随快照再次交付。
        return new WorkflowSnapshot(snapshot.workflowName(), snapshot.definitionVersion(), snapshot.nodeId(),
                snapshot.nodeVisitId(), businessData, activeReactState, pendingQuestion, null);
    }

    /** 节点内 ReAct 子循环的返回结果：完成时含 answerText，暂停时含 activeReactState 与 pendingQuestion。 */
    public record ReactNodeOutcome(String answerText, WorkflowReactState activeReactState, PendingQuestion pendingQuestion) {}
}
