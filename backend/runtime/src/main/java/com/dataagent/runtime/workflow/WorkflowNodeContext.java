package com.dataagent.runtime.workflow;

import com.dataagent.model.agent.AgentState;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.UserAnswer;
import com.dataagent.model.exception.WorkflowPausedException;
import com.dataagent.model.workflow.WorkflowReactState;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.runtime.agent.ReactAgent;
import com.dataagent.runtime.agent.RunExecution;
import com.dataagent.runtime.helper.ConversationTranscript;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.Getter;
import lombok.experimental.Accessors;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;

/** 一次节点访问。代码提问与 Agent 提问都在原访问上等待，答复只消费一次。 */
@Accessors(fluent = true)
public final class WorkflowNodeContext {
    private static final Pattern FIELD = Pattern.compile("(?<!\\{)\\{([a-zA-Z_][a-zA-Z0-9_]*)\\}(?!\\})");

    private final WorkflowSnapshot snapshot;
    private final RunExecution run;
    @Getter private final Map<String, Object> businessData;
    @Getter private PendingQuestion pendingQuestion;
    private WorkflowReactState frame;
    private UserAnswer answer;

    WorkflowNodeContext(WorkflowSnapshot snapshot, RunExecution run) {
        this.snapshot = snapshot;
        this.run = run;
        businessData = ConversationTranscript.copyValues(snapshot.businessData());
        frame = snapshot.activeReactState();
        pendingQuestion = snapshot.pendingQuestion();
        answer = snapshot.answer();
    }

    public Map<String, Object> toolContext() {
        return run.toolContext();
    }

    public UserAnswer askHuman(PendingQuestion question) {
        if (pendingQuestion == null) pendingQuestion = question;
        if (answer == null) throw new WorkflowPausedException();
        if (!pendingQuestion.accepts(answer.questionReply(), answer.answerText())) {
            throw new IllegalStateException("答复与待答问题不匹配");
        }
        UserAnswer result = answer;
        answer = null;
        pendingQuestion = null;
        return result;
    }

    public void runAgent(ReactAgent agent, String instructionTemplate, String outputKey) {
        AgentState state;
        if (frame == null) {
            Matcher matcher = FIELD.matcher(instructionTemplate);
            StringBuilder rendered = new StringBuilder();
            String firstNonBlankFieldValue = null;
            while (matcher.find()) {
                String fieldValue = Objects.toString(businessData.get(matcher.group(1)), "");
                if (firstNonBlankFieldValue == null && !fieldValue.isBlank()) firstNonBlankFieldValue = fieldValue;
                matcher.appendReplacement(rendered, Matcher.quoteReplacement(fieldValue));
            }
            matcher.appendTail(rendered);
            String nodeInstruction = rendered.toString();
            String agentInput = firstNonBlankFieldValue == null ? nodeInstruction : firstNonBlankFieldValue;
            state = new AgentState(List.of(new SystemMessage(agent.systemPrompt()), new UserMessage(nodeInstruction)), businessData);
            agent.run(run, state, agentInput, null);
        } else {
            if (!frame.nodeVisitId().equals(snapshot.nodeVisitId()) || !frame.agentName().equals(agent.agentName())) {
                throw new IllegalStateException("活动 ReAct 与当前访问不匹配");
            }
            state = new AgentState(frame.messages(), businessData);
            state.setModelIteration(frame.modelIterationCount());
            state.setPendingToolBatch(frame.pendingToolBatch());
            agent.run(run, state, null, askHuman(pendingQuestion));
        }

        if (state.getPendingToolBatch() != null) {
            frame = new WorkflowReactState(snapshot.nodeVisitId(), agent.agentName(), state.messages(),
                    state.getModelIteration(), state.getPendingToolBatch());
            pendingQuestion = state.pendingQuestion();
            throw new WorkflowPausedException();
        }
        frame = null;
        businessData.put(outputKey, state.lastAssistant().getText());
    }

    WorkflowSnapshot waiting() {
        return new WorkflowSnapshot(snapshot.workflowName(), snapshot.definitionVersion(), snapshot.nodeId(),
                snapshot.nodeVisitId(), businessData, frame, pendingQuestion, null);
    }
}
