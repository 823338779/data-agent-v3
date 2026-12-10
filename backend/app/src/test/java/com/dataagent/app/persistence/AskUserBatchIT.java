package com.dataagent.app.persistence;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.persistence.CheckpointState;
import com.dataagent.model.persistence.RunStartContext;
import com.dataagent.app.PostgresSaver;
import com.dataagent.runtime.persistence.Saver;
import org.mockito.ArgumentCaptor;
import com.dataagent.model.agent.AgentEvent;
import com.dataagent.model.agent.AgentEventTypeEnum;
import com.dataagent.runtime.persistence.ActiveConversationRunException;
import com.dataagent.tool.chat.AskUserTool;
import java.util.concurrent.atomic.AtomicReference;

import com.dataagent.runtime.agent.ReactAgent;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.ai.chat.messages.Message;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.QuestionReply;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;
import reactor.core.publisher.Flux;

import static com.dataagent.app.persistence.PostgresTestDatabase.ADMIN;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class AskUserBatchIT {
    private static final AccountIdentity IDENTITY = new AccountIdentity(ADMIN);
    @RegisterExtension
    final PostgresTestDatabase database = new PostgresTestDatabase();

    @Test
    void chatExecutesToolMarkedForConfirmationInTheSameRun() {
        Saver saver = mock(Saver.class);
        RunStartContext start = new RunStartContext("run", CheckpointState.empty(), false);
        ToolCallback write = writeTool();
        ChatModel model = mock(ChatModel.class);
        AssistantMessage batch = AssistantMessage.builder().toolCalls(List.of(call("W1", 1))).build();
        when(model.stream(any(Prompt.class))).thenReturn(output(batch), output(new AssistantMessage("完成")));
        ReactAgent agent = new ReactAgent.Builder().model(model).saver(saver)
                .tools(write).build();
        AgentEvent completed = agent.streamAdmitted(IDENTITY, "执行写入", "direct", Map.of(), null, start, Runnable::run, Map.of()).blockLast();
        assertThat(completed.getText()).isEqualTo("完成");
        assertThat(completed.getPendingQuestion()).isNull();
        verify(write).call(eq("{\"n\":1}"), any());
    }

    @Test
    void mixedChatQuestionExecutesOnceAndClaimsOneReply() {
        try (ConfigurableApplicationContext app = database.startApp()) {
            Saver saver = app.getBean(PostgresSaver.class);
            AskUserTool ask = spy(new AskUserTool());
            ToolCallback write = writeTool();
            ChatModel model = mock(ChatModel.class);
            AssistantMessage batch = AssistantMessage.builder().toolCalls(List.of(call("W1",1),
                    new AssistantMessage.ToolCall("Q7","function","ask_user","{\"question\":\"哪周？\"}"), call("W2",2))).build();
            when(model.stream(any(Prompt.class))).thenReturn(output(batch), output(new AssistantMessage("完成")));
            ReactAgent.Builder agent = new ReactAgent.Builder().saver(saver).model(model)
                    .tools(ask,write);
            RunStartContext start = saver.begin(IDENTITY, "mixed", new UserMessage("请统计"), null);
            List<AgentEvent> events = agent.build().streamAdmitted(IDENTITY, "请统计", "mixed", Map.of(), null,
                    start, Runnable::run, Map.of()).collectList().block();
            verify(ask).call(anyString());
            verify(write).call(eq("{\"n\":1}"), any());
            verify(write, never()).call(eq("{\"n\":2}"), any());
            assertThat(events).extracting(AgentEvent::getType).contains(AgentEventTypeEnum.TOOL_STARTED, AgentEventTypeEnum.TOOL_COMPLETED);
            PendingQuestion question = saver.snapshot(IDENTITY,"mixed").orElseThrow().getPendingQuestion();
            QuestionReply feedback = new QuestionReply(question.interruptionId(), "Q7");
            AtomicReference<Runnable> resume = new AtomicReference<>();
            RunStartContext resumed = saver.begin(IDENTITY, "mixed", new UserMessage("上周"), feedback);
            Flux<AgentEvent> winner = agent.build().streamAdmitted(IDENTITY, "上周", "mixed", Map.of(), feedback,
                    resumed, resume::set, Map.of());
            assertThatThrownBy(() -> saver.begin(IDENTITY, "mixed", new UserMessage("重发"), feedback))
                    .isInstanceOf(ActiveConversationRunException.class);
            resume.get().run();
            assertThat(winner.blockLast().getText()).isEqualTo("完成");
            verify(write).call(eq("{\"n\":1}"),any());
            verify(write).call(eq("{\"n\":2}"),any());
            verify(ask).call(anyString());
            ArgumentCaptor<Prompt> prompts = ArgumentCaptor.forClass(Prompt.class);
            verify(model, times(2)).stream(prompts.capture());
            List<Message> history = prompts.getValue().getInstructions();
            ToolResponseMessage results = (ToolResponseMessage) history.get(history.size()-1);
            assertThat(results.getResponses()).extracting(r -> r.responseData()).containsExactly("完成写入","上周","完成写入");
            assertThat(results.getResponses()).extracting(ToolResponseMessage.ToolResponse::id).containsExactly("W1","Q7","W2");
            List<org.springframework.ai.chat.messages.part.ToolResultPart> publicReceipts = saver.snapshot(IDENTITY, "mixed")
                    .orElseThrow().getRuns().stream().flatMap(run -> run.getMessages().stream())
                    .filter(ToolResponseMessage.class::isInstance).map(ToolResponseMessage.class::cast)
                    .flatMap(message -> message.getResults().stream()).toList();
            assertThat(publicReceipts).extracting(org.springframework.ai.chat.messages.part.ToolResultPart::id)
                    .containsExactly("W1", "Q7", "W2");
            assertThat(publicReceipts.get(2).attributes()).containsEntry(
                    com.dataagent.runtime.helper.ConversationTranscript.TOOL_ORIGIN_RUN, start.getRunId());
        }
    }

    @Test
    void validatesWholeBatchAndPublishesOnlyCommittedQuestions() {
        Saver saver = mock(Saver.class);
        RunStartContext start = new RunStartContext("run", CheckpointState.empty(), false);
        doThrow(new IllegalStateException("存储失败")).when(saver).finishCompleted(any(),anyString(),anyInt(),anyInt(),any(),any());
        ChatModel model = mock(ChatModel.class);
        AskUserTool tool = spy(new AskUserTool());
        ReactAgent.Builder agent = new ReactAgent.Builder().model(model).saver(saver)
                .tools(tool);
        AssistantMessage.ToolCall ask = new AssistantMessage.ToolCall("Q7","function","ask_user","{\"question\":\"哪周？\"}");
        for (List<AssistantMessage.ToolCall> calls : List.of(List.of(ask,call("unknown",1)),List.of(ask,
                new AssistantMessage.ToolCall("Q7","function","ask_user",ask.arguments())),List.of(ask))) {
            when(model.stream(any(Prompt.class))).thenReturn(output(AssistantMessage.builder().toolCalls(calls).build()));
            List<AgentEvent> events = agent.build().streamAdmitted(IDENTITY, "提问", "save-fails", Map.of(), null,
                    start, Runnable::run, Map.of()).collectList().block();
            assertThat(events).extracting(AgentEvent::getType).contains(AgentEventTypeEnum.ERROR).doesNotContain(AgentEventTypeEnum.COMPLETED);
            assertThat(events).allMatch(event -> event.getPendingQuestion() == null);
        }
        verify(tool).call(anyString());
        verify(saver).finishCompleted(any(),anyString(),anyInt(),anyInt(),any(),any());
    }

    @Test
    void claimedQuestionCannotReplayAfterTheNextModelFails() {
        try (ConfigurableApplicationContext app = database.startApp()) {
            Saver saver = app.getBean(PostgresSaver.class);
            ToolCallback write = writeTool();
            ChatModel model = mock(ChatModel.class);
            AssistantMessage batch = AssistantMessage.builder().toolCalls(List.of(
                    new AssistantMessage.ToolCall("Q", "function", "ask_user", "{\"question\":\"哪周？\"}"),
                    call("W", 2))).build();
            when(model.stream(any(Prompt.class))).thenReturn(output(batch)).thenThrow(new IllegalStateException("模型故障"));
            ReactAgent.Builder agent = new ReactAgent.Builder().saver(saver).model(model).tools(new AskUserTool(), write);
            RunStartContext start = saver.begin(IDENTITY, "failed-reply", new UserMessage("统计"), null);
            agent.build().streamAdmitted(IDENTITY, "统计", "failed-reply", Map.of(), null, start, Runnable::run, Map.of()).blockLast();
            PendingQuestion question = saver.snapshot(IDENTITY, "failed-reply").orElseThrow().getPendingQuestion();
            QuestionReply feedback = new QuestionReply(question.interruptionId(), question.toolCallId());
            RunStartContext reply = saver.begin(IDENTITY, "failed-reply", new UserMessage("上周"), feedback);
            AgentEvent failed = agent.build().streamAdmitted(IDENTITY, "上周", "failed-reply", Map.of(), feedback,
                    reply, Runnable::run, Map.of()).blockLast();
            assertThat(failed.getType()).isEqualTo(AgentEventTypeEnum.ERROR);
            assertThatThrownBy(() -> saver.begin(IDENTITY, "failed-reply", new UserMessage("上周"), feedback))
                    .isInstanceOf(com.dataagent.runtime.toolexecutor.StaleQuestionReplyException.class);
            verify(write).call(eq("{\"n\":2}"), any());
            assertThat(saver.snapshot(IDENTITY, "failed-reply").orElseThrow().getPendingQuestion()).isNull();
        }
    }

    private static ToolCallback writeTool() {
        ToolCallback write = mock(ToolCallback.class);
        when(write.getToolDefinition()).thenReturn(ToolDefinition.builder().name("write").description("write").inputSchema("{}").build());
        when(write.getToolMetadata()).thenReturn(ToolMetadata.builder().requiresConfirmation(true).build());
        when(write.call(anyString(), any())).thenReturn("完成写入");
        return write;
    }

    private static AssistantMessage.ToolCall call(String id, int n) {
        return new AssistantMessage.ToolCall(id, "function", "write", "{\"n\":" + n + "}");
    }

    private static Flux<ChatResponse> output(AssistantMessage message) {
        return Flux.just(new ChatResponse(List.of(new Generation(message))));
    }
}
