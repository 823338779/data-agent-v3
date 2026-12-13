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

    private final RunExecution run;
    private WorkflowSnapshot snapshot;

    WorkflowNodeContext(WorkflowSnapshot snapshot, RunExecution run) {
        this.run = run;
        this.snapshot = snapshot.withNodeState(ConversationTranscript.copyState(snapshot.nodeState()));
    }

    public Map<String, Object> businessData() {
        return snapshot.businessData();
    }

    public PendingQuestion pendingQuestion() {
        return snapshot.pendingQuestion();
    }

    public Map<String, Object> toolContext() {
        return run.toolContext();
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
        AgentState state = snapshot.nodeState();
        if (snapshot.activeAgentName() == null) {
            Matcher matcher = FIELD.matcher(instructionTemplate);
            StringBuilder rendered = new StringBuilder();
            String firstNonBlankFieldValue = null;
            while (matcher.find()) {
                String fieldValue = Objects.toString(businessData().get(matcher.group(1)), "");
                if (firstNonBlankFieldValue == null && !fieldValue.isBlank()) firstNonBlankFieldValue = fieldValue;
                matcher.appendReplacement(rendered, Matcher.quoteReplacement(fieldValue));
            }
            matcher.appendTail(rendered);
            String nodeInstruction = rendered.toString();
            String agentInput = firstNonBlankFieldValue == null ? nodeInstruction : firstNonBlankFieldValue;
            state.replaceMessages(List.of(new SystemMessage(agent.systemPrompt()), new UserMessage(nodeInstruction)));
            agent.run(run, state, agentInput, null);
        } else {
            if (!snapshot.nodeVisitId().equals(snapshot.activeVisitId()) || !snapshot.activeAgentName().equals(agent.agentName())) {
                throw new IllegalStateException("活动 ReAct 与当前访问不匹配");
            }
            if (snapshot.answer() == null) throw new WorkflowPausedException();
            agent.run(run, state, null, snapshot.answer());
        }

        if (state.getPendingToolBatch() != null) {
            snapshot = snapshot.withAgent(agent.agentName(), state);
            throw new WorkflowPausedException();
        }
        businessData().put(outputKey, state.lastAssistant().getText());
        AgentState next = new AgentState(List.of(), businessData());
        // 只有恢复暂停的 Agent 才消费它的答复，直接提问的答复留给 askHuman。
        snapshot = snapshot.activeAgentName() == null ? snapshot.withNodeState(next) : snapshot.withAgent(null, next);
    }

    WorkflowSnapshot waiting() {
        return snapshot;
    }
}
