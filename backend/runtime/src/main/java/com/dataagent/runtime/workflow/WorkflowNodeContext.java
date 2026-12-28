package com.dataagent.runtime.workflow;

import com.dataagent.model.agent.AgentState;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.UserAnswer;
import com.dataagent.model.exception.WorkflowPausedException;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.runtime.agent.ReactAgent;
import com.dataagent.runtime.agent.RunExecution;
import com.dataagent.runtime.helper.ConversationTranscript;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;

/** 一次节点访问。代码提问与 Agent 提问都在原访问上等待，答复只消费一次。 */
public final class WorkflowNodeContext {
    private static final Pattern FIELD = Pattern.compile("(?<!\\{)\\{([a-zA-Z_][a-zA-Z0-9_]*)\\}(?!\\})");

    private final RunExecution runExecution;
    private WorkflowSnapshot snapshot;

    WorkflowNodeContext(WorkflowSnapshot snapshot, RunExecution runExecution) {
        this.runExecution = runExecution;
        this.snapshot = snapshot.withNodeState(ConversationTranscript.copyState(snapshot.nodeState()));
    }

    public Map<String, Object> businessData() {
        return snapshot.businessData();
    }

    public boolean stoppedForOds() {
        return businessData().containsKey("odsStopCode");
    }

    public PendingQuestion pendingQuestion() {
        return snapshot.pendingQuestion();
    }

    public Map<String, Object> toolContext() {
        return runExecution.state().toolContext();
    }

    public UserAnswer askHuman(PendingQuestion question) {
        if (pendingQuestion() == null) snapshot = snapshot.withDirectQuestion(question);
        UserAnswer answer = snapshot.answer();
        if (answer == null) throw new WorkflowPausedException();
        if (!pendingQuestion().accepts(answer.questionReply(), answer.answerText())) {
            throw new IllegalStateException("答复与待答问题不匹配");
        }
        snapshot = snapshot.withDirectQuestion(null).withAnswer(null);
        return answer;
    }

    public void runAgent(ReactAgent agent, String instructionTemplate, String outputKey) {
        // 取出当前节点的子 Agent 状态（包含消息历史、迭代计数与可能挂起的工具批次）。
        AgentState state = snapshot.nodeState();
        // 判断当前节点是首次启动子 Agent，还是从子 Agent 的 ask_user 暂停中恢复。
        if (snapshot.activeAgentName() == null) {
            // 匹配指令模板中的 {field} 占位符，准备用当前工作流业务数据渲染。
            Matcher matcher = FIELD.matcher(instructionTemplate);
            // 用来拼接渲染后的完整节点指令文本。
            StringBuilder rendered = new StringBuilder();
            // 逐个查找模板中的占位符。
            while (matcher.find()) {
                // 按占位符名称从工作流 businessData 中取值，缺省时转为空字符串。
                String fieldValue = Objects.toString(businessData().get(matcher.group(1)), "");
                // 将当前占位符替换为实际值（转义 $ 和 \ 防止被正则当作分组引用）。
                matcher.appendReplacement(rendered, Matcher.quoteReplacement(fieldValue));
            }
            // 追加最后一个占位符之后的剩余模板文本。
            matcher.appendTail(rendered);
            // 得到最终传给子 Agent 的节点任务指令。
            String nodeInstruction = rendered.toString();
            // 用子 Agent 的系统提示词和渲染后的任务指令初始化本节点的独立消息列表。
            state.replaceMessages(List.of(new SystemMessage(agent.systemPrompt()), new UserMessage(nodeInstruction)));
            // 首次启动子 Agent 执行 ReAct 循环（无待消费答复，且工作流节点内不允许嵌套启动其他工作流）。
            agent.run(runExecution, state, null, null);
        } else {
            // 恢复分支：校验活动子 Agent 的访问 ID 和名称与当前节点访问完全一致，防止错位恢复。
            if (!snapshot.nodeVisitId().equals(snapshot.activeVisitId()) || !snapshot.activeAgentName().equals(agent.agentName())) {
                throw new IllegalStateException("活动 ReAct 与当前访问不匹配");
            }
            // 若尚未收到用户答复，直接抛出暂停异常，保持当前等待快照不变。
            if (snapshot.answer() == null) throw new WorkflowPausedException();
            // 将受理时绑定在快照上的用户答复交给子 Agent，从上次 ask_user 断点继续执行。
            agent.run(runExecution, state, snapshot.answer(), null);
        }

        // 若子 Agent 本次运行因调用 ask_user 再次挂起，记录活动子 Agent 名称与最新状态并中断当前节点执行。
        if (state.getPendingToolBatch() != null) {
            // 把暂停中的子 Agent 名称和内部状态写回快照，供 WorkflowGraph 持久化为 WAITING。
            snapshot = snapshot.withAgent(agent.agentName(), state);
            // 抛出流程控制异常通知 WorkflowGraph 本节点尚未结束，需要暂停等待用户输入。
            throw new WorkflowPausedException();
        }
        // 子 Agent 已完整结束：将其最后一条助手回复写入工作流共享业务数据，供后续节点引用。
        if (!stoppedForOds()) businessData().put(outputKey, state.lastAssistant().getText());
        // 清空本节点的子 Agent 临时对话历史，只保留更新后的业务数据。
        AgentState next = new AgentState(List.of(), businessData());
        // 首次跑完只更新节点状态；若是恢复暂停的子 Agent，则同时清空活动子 Agent 标记并消费其 answer，避免误清 askHuman 的答复。
        snapshot = snapshot.activeAgentName() == null ? snapshot.withNodeState(next) : snapshot.withAgent(null, next);
    }

    WorkflowSnapshot snapshot() {
        return snapshot;
    }
}
