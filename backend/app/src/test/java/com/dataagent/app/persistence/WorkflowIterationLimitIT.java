package com.dataagent.app.persistence;

import com.dataagent.app.PostgresSaver;
import com.dataagent.app.workflow.WorkflowChatRuntime;
import com.dataagent.app.workflow.DbtModelingWorkflow;
import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AgentEvent;
import com.dataagent.model.agent.AgentEventTypeEnum;
import com.dataagent.model.agent.AgentTerminalStatus;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.QuestionReply;
import com.dataagent.model.persistence.ConversationRun;
import com.dataagent.model.persistence.ConversationRunStatus;
import com.dataagent.persistence.entity.WorkflowInstanceEntity;
import com.dataagent.persistence.service.WorkflowStore;
import com.dataagent.runtime.agent.ReactAgent;
import com.dataagent.runtime.toolexecutor.StaleQuestionReplyException;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.context.ConfigurableApplicationContext;
import reactor.core.publisher.Flux;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class WorkflowIterationLimitIT {
    @RegisterExtension final PostgresTestDatabase database = new PostgresTestDatabase();

    @Test
    void endsResumedVisitAtItsOwnLimitAndReleasesTheSession() {
        try (ConfigurableApplicationContext app = database.startApp()) {
            AccountIdentity user = new AccountIdentity(PostgresTestDatabase.ADMIN);
            PostgresSaver saver = app.getBean(PostgresSaver.class);
            ChatModel model = mock(ChatModel.class);
            when(model.stream(any(Prompt.class))).thenReturn(
                    call("h", "startWorkFlow", "{\"workflow\":\"dbt-modeling\",\"request\":\"退款模型\"}"), response(new AssistantMessage("需求")),
                    call("q1", "ask_user", "{\"question\":\"分支？\"}"), call("q2", "ask_user", "{\"question\":\"口径？\"}"),
                    response(new AssistantMessage("普通回答")));
            Supplier<ReactAgent.Builder> agents = () -> new ReactAgent.Builder().model(model).saver(saver).maxIterations(2);
            WorkflowChatRuntime chat = new WorkflowChatRuntime(saver, List.of(app.getBean(DbtModelingWorkflow.class)), agents, List.of());
            String session = "limited";
            PendingQuestion first = chat.stream(user, session, "建模", null, Map.of(), Runnable::run)
                    .blockLast().getPendingQuestion();
            PendingQuestion second = chat.stream(user, session, "main", reply(first), Map.of(), Runnable::run)
                    .blockLast().getPendingQuestion();
            AgentEvent last = chat.stream(user, session, "退款日", reply(second), Map.of(), Runnable::run).blockLast();

            assertThat(last.getType()).isEqualTo(AgentEventTypeEnum.COMPLETED);
            assertThat(last.getTerminalStatus()).isEqualTo(AgentTerminalStatus.ITERATION_LIMIT);
            assertThat(last.getModelIteration()).isEqualTo(2);
            verify(model, times(4)).stream(any(Prompt.class));
            List<ConversationRun> runs = saver.snapshot(user, session).orElseThrow().getRuns();
            assertThat(runs.get(2).getRunStatus()).isEqualTo(ConversationRunStatus.ITERATION_LIMIT);
            assertThat(runs.get(2).getStatusNote()).contains("轮次");
            assertThat(saver.snapshot(user, session).orElseThrow().getPendingQuestion()).isNull();
            WorkflowInstanceEntity workflow = app.getBean(WorkflowStore.class).lambdaQuery()
                    .eq(WorkflowInstanceEntity::getSessionId, session)
                    .one();
            assertThat(workflow.getStatus()).isEqualTo("ITERATION_LIMIT");
            assertThatThrownBy(() -> chat.stream(user, session, "重复答复", reply(second), Map.of(), Runnable::run))
                    .isInstanceOf(StaleQuestionReplyException.class);
            assertThat(chat.stream(user, session, "新问题", null, Map.of(), Runnable::run).blockLast().getText())
                    .isEqualTo("普通回答");
        }
    }

    private static QuestionReply reply(PendingQuestion pending) {
        return new QuestionReply(pending.toolCallId());
    }

    private static Flux<ChatResponse> call(String id, String name, String arguments) {
        return response(AssistantMessage.builder().toolCalls(List.of(new AssistantMessage.ToolCall(id, "function", name, arguments))).build());
    }

    private static Flux<ChatResponse> response(AssistantMessage assistant) {
        return Flux.just(new ChatResponse(List.of(new Generation(assistant))));
    }
}
