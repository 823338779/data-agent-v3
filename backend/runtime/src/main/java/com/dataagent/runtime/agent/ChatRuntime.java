package com.dataagent.runtime.agent;

import com.dataagent.model.agent.AgentState;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.QuestionReply;
import com.dataagent.model.chat.UserAnswer;
import com.dataagent.model.exception.ReactIterationLimitException;
import com.dataagent.model.exception.ToolScopeChangedException;
import com.dataagent.model.persistence.ConversationRunStatus;
import com.dataagent.model.workflow.WorkflowHandoff;
import com.dataagent.runtime.workflow.WorkflowRunner;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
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
    private final WorkflowRunner workflows;

    public boolean configured() {
        return chatAgent.isPresent();
    }

    public void run(RunExecution run, String userInput, QuestionReply reply) {
        RunState runState = run.state();
        run.events().started();
        if (runState.inWorkflow()) {
            workflows.resume(run, userInput);
        } else {
            try {
                AgentState state = runState.chatState();
                ReactAgent agent = chatAgent.orElseThrow();
                if (state == null) {
                    state = new AgentState(List.of(new SystemMessage(agent.systemPrompt())));
                    runState.initializeChatState(state);
                }
                UserAnswer answer = null;
                if (state.getPendingToolBatch() == null) {
                    state.appendMessage(new UserMessage(userInput));
                } else {
                    answer = new UserAnswer(reply, userInput, Instant.now().toString());
                }
                WorkflowHandoff handoff = agent.run(run, state, answer);
                if (handoff != null) {
                    workflows.start(run, userInput, handoff);
                    return;
                }
                AssistantMessage visible = visibleReply(state);
                run.persistence().finishCompleted(runState, visible);
                int iteration = runState.modelIteration();
                run.events().modelCompleted(iteration, visible.getText());
                run.events().complete(iteration, visible.getText(), state.pendingQuestion());
            } catch (ReactIterationLimitException limit) {
                run.persistence().finishIncomplete(runState, ConversationRunStatus.ITERATION_LIMIT, limit.getMessage());
                run.events().iterationLimit(runState.modelIteration());
            } catch (RuntimeException failure) {
                log.warn("对话运行异常：{}", failure.getClass().getSimpleName());
                String note = failure instanceof ToolScopeChangedException ? failure.getMessage() : "本轮未完成，请检查模型或对话存储后重试。";
                try {
                    if (!runState.inWorkflow()) {
                        run.persistence().finishIncomplete(runState, ConversationRunStatus.FAILED, note);
                    }
                } catch (RuntimeException storageFailure) {
                    log.warn("写入失败终态异常：{}", storageFailure.getClass().getSimpleName());
                }
                run.events().error(runState.modelIteration(), note);
            }
        }
    }

    /** 提问只展示正文，断点内仍保留原始调用批次。 */
    private AssistantMessage visibleReply(AgentState state) {
        AssistantMessage reply = state.lastAssistant();
        PendingQuestion question = state.pendingQuestion();
        if (question == null) {
            return reply;
        }
        String prefix = reply.getText().isBlank() ? "" : reply.getText() + "\n";
        return new AssistantMessage(prefix + question.questionText());
    }
}
