package com.dataagent.runtime.agent;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AgentEvent;
import com.dataagent.model.agent.AgentState;
import com.dataagent.model.chat.AdmittedRun;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.QuestionReply;
import com.dataagent.model.chat.UserAnswer;
import com.dataagent.model.exception.ReactIterationLimitException;
import com.dataagent.model.exception.ToolScopeChangedException;
import com.dataagent.model.persistence.ConversationRunStatus;
import com.dataagent.model.persistence.RunStartContext;
import com.dataagent.runtime.helper.ConversationTranscript;
import com.dataagent.runtime.persistence.ConversationStore;
import com.dataagent.runtime.workflow.WorkflowRunner;
import java.time.Instant;
import java.util.Optional;
import java.util.function.Consumer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.stereotype.Component;

/** 已受理聊天的唯一入口。工作流一旦接管，由工作流负责提交终态。 */
@Slf4j
@Component
@RequiredArgsConstructor
public final class ChatRuntime {
    private final Optional<ReactAgent> chatAgent;
    private final ConversationStore store;
    private final WorkflowRunner workflows;

    public boolean configured() {
        return chatAgent.isPresent();
    }

    public void run(AccountIdentity identity, String sessionId, String userInput, QuestionReply reply,
            AdmittedRun admitted, Consumer<AgentEvent> events) {
        RunStartContext start = admitted.runStartContext();
        RunExecution runExecution = new RunExecution(identity, sessionId, start.getRunId(), admitted.toolContextValues(), events, store);
        events.accept(AgentEvent.started(sessionId));
        if (start.getWorkflowBinding() != null) {
            workflows.resume(runExecution, userInput, start.getWorkflowBinding(), start.getCheckpointState());
            return;
        }

        try {
            AgentState state = ConversationTranscript.restoreState(start.getCheckpointState());
            ReactAgent agent = chatAgent.orElseThrow();
            if (!start.isCheckpointRestored()) {
                state.appendMessage(new SystemMessage(agent.systemPrompt()));
            }
            UserAnswer answer = null;
            if (state.getPendingToolBatch() == null) {
                state.appendMessage(new UserMessage(userInput));
            } else {
                answer = new UserAnswer(reply, userInput, Instant.now().toString());
            }
            agent.run(runExecution, state, userInput, answer);
            if (state.getWorkflowHandoff() != null) {
                workflows.start(runExecution, userInput, state);
                return;
            }
            AssistantMessage visible = visibleReply(state);
            store.finishCompleted(identity, runExecution.runId(), runExecution.nextSequence(), runExecution.modelIteration(),
                    ConversationTranscript.checkpoint(state), visible);
            runExecution.modelCompleted(visible.getText());
            runExecution.complete(visible.getText(), state.pendingQuestion());
        } catch (ReactIterationLimitException limit) {
            runExecution.finishIncomplete(ConversationRunStatus.ITERATION_LIMIT, limit.getMessage());
            runExecution.iterationLimit();
        } catch (RuntimeException failure) {
            log.warn("对话运行异常：{}", failure.getClass().getSimpleName());
            String note = failure instanceof ToolScopeChangedException ? failure.getMessage() : "本轮未完成，请检查模型或对话存储后重试。";
            try {
                runExecution.finishIncomplete(ConversationRunStatus.FAILED, note);
            } catch (RuntimeException storageFailure) {
                log.warn("写入失败终态异常：{}", storageFailure.getClass().getSimpleName());
            }
            runExecution.error(note);
        }
    }

    /** 提问只展示正文，断点内仍保留原始调用批次。 */
    private AssistantMessage visibleReply(AgentState state) {
        AssistantMessage reply = state.lastAssistant();
        PendingQuestion question = state.pendingQuestion();
        if (question == null) return reply;
        if ("memory".equals(question.questionKind())) return new AssistantMessage(reply.getText());
        String prefix = reply.getText().isBlank() ? "" : reply.getText() + "\n";
        return new AssistantMessage(prefix + question.questionText());
    }
}
