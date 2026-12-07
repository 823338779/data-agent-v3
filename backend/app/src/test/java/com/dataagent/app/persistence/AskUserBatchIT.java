package com.dataagent.app.persistence;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.persistence.CheckpointState;
import com.dataagent.model.persistence.RunStartContext;
import com.dataagent.app.PostgresSaver;
import com.dataagent.runtime.persistence.Saver;
import com.dataagent.runtime.persistence.CheckpointSaver;
import com.dataagent.runtime.workflow.StaleWorkflowFeedbackException;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.mockito.ArgumentCaptor;
import java.time.Instant;
import com.dataagent.model.agent.AgentEvent;
import com.dataagent.model.agent.AgentEventTypeEnum;
import com.dataagent.runtime.persistence.ActiveConversationRunException;
import com.dataagent.tool.workflow.AskUserTool;
import java.util.concurrent.atomic.AtomicReference;

import com.dataagent.runtime.agent.ReactAgent;
import com.dataagent.runtime.toolexecutor.AgentToolCallingManager;
import com.dataagent.runtime.workflow.ChatWorkflow;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.ai.chat.messages.Message;
import com.dataagent.model.workflow.PendingQuestion;
import com.dataagent.model.workflow.WorkflowFeedback;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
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
        when(saver.begin(any(), anyString(), any(), isNull(), eq(false))).thenReturn(
                new RunStartContext("run", CheckpointState.empty(), false));
        ToolCallback write = writeTool();
        ChatModel model = mock(ChatModel.class);
        AssistantMessage batch = AssistantMessage.builder().toolCalls(List.of(call("W1", 1))).build();
        when(model.stream(any(Prompt.class))).thenReturn(output(batch), output(new AssistantMessage("完成")));
        ReactAgent agent = new ReactAgent.Builder().model(model).saver(saver)
                .agentToolCallingManager(new AgentToolCallingManager.Builder().tools(write).build()).build();
        AgentEvent completed = agent.stream(IDENTITY, "执行写入", "direct", Map.of(), null, Runnable::run).blockLast();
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
                    new AssistantMessage.ToolCall("Q7","function","ask_user","{\"question\":\"哪周？\"}"))).build();
            when(model.stream(any(Prompt.class))).thenReturn(output(batch), output(new AssistantMessage("完成")));
            ChatWorkflow workflow = mock(ChatWorkflow.class);
            when(workflow.description()).thenReturn("分析");
            ReactAgent.Builder agent = new ReactAgent.Builder().saver(saver).model(model).workflow(workflow)
                    .agentToolCallingManager(new AgentToolCallingManager.Builder().tools(ask,write).build());
            List<AgentEvent> events = agent.build().stream(IDENTITY,"请统计","mixed",Map.of(),null,Runnable::run).collectList().block();
            verify(ask).call(anyString());
            verify(write, never()).call(anyString(), any());
            assertThat(events).extracting(AgentEvent::getType).doesNotContain(AgentEventTypeEnum.TOOL_STARTED, AgentEventTypeEnum.TOOL_COMPLETED);
            PendingQuestion question = saver.snapshot(IDENTITY,"mixed",true).orElseThrow().getPendingQuestion();
            WorkflowFeedback feedback = new WorkflowFeedback(question.interruptionId(), "Q7");
            AtomicReference<Runnable> resume = new AtomicReference<>();
            Flux<AgentEvent> winner = agent.build().stream(IDENTITY,"上周","mixed",Map.of(),feedback,resume::set);
            assertThatThrownBy(() -> agent.build().stream(IDENTITY,"重发","mixed",Map.of(),feedback,Runnable::run))
                    .isInstanceOf(ActiveConversationRunException.class);
            resume.get().run();
            assertThat(winner.blockLast().getText()).isEqualTo("完成");
            verify(write).call(eq("{\"n\":1}"),any());
            verify(ask).call(anyString());
            verify(workflow, never()).start(any(),any(),any(),any());
            verify(workflow, never()).resume(any(),any(),any(),any());
            org.mockito.ArgumentCaptor<Prompt> prompts = org.mockito.ArgumentCaptor.forClass(Prompt.class);
            verify(model, times(2)).stream(prompts.capture());
            List<Message> history = prompts.getValue().getInstructions();
            ToolResponseMessage results = (ToolResponseMessage) history.get(history.size()-1);
            assertThat(results.getResponses()).extracting(r -> r.responseData()).containsExactly("完成写入","上周");
        }
    }

    @Test
    void validatesWholeBatchAndPublishesOnlyCommittedQuestions() {
        Saver saver = mock(Saver.class);
        when(saver.begin(any(), anyString(), any(), isNull(), eq(false))).thenReturn(
                new RunStartContext("run", CheckpointState.empty(), false));
        doThrow(new IllegalStateException("存储失败")).when(saver).finishCompleted(any(),anyString(),anyInt(),anyInt(),any(),any());
        ChatModel model = mock(ChatModel.class);
        AskUserTool tool = spy(new AskUserTool());
        ReactAgent.Builder agent = new ReactAgent.Builder().model(model).saver(saver)
                .agentToolCallingManager(new AgentToolCallingManager.Builder().tools(tool).build());
        AssistantMessage.ToolCall ask = new AssistantMessage.ToolCall("Q7","function","ask_user","{\"question\":\"哪周？\"}");
        for (List<AssistantMessage.ToolCall> calls : List.of(List.of(ask,call("unknown",1)),List.of(ask,
                new AssistantMessage.ToolCall("Q8","function","ask_user",ask.arguments())),List.of(ask))) {
            when(model.stream(any(Prompt.class))).thenReturn(output(AssistantMessage.builder().toolCalls(calls).build()));
            List<AgentEvent> events = agent.build().stream(IDENTITY,"提问","save-fails",Map.of(),null,Runnable::run).collectList().block();
            assertThat(events).extracting(AgentEvent::getType).contains(AgentEventTypeEnum.ERROR).doesNotContain(AgentEventTypeEnum.COMPLETED);
            assertThat(events).allMatch(event -> event.getPendingQuestion() == null);
        }
        verify(tool).call(anyString());
        verify(saver).finishCompleted(any(),anyString(),anyInt(),anyInt(),any(),any());
    }

    @Test
    void startsInvitedWorkflowOnlyAfterSelectingStart() {
        ChatWorkflow workflow = mock(ChatWorkflow.class);
        when(workflow.description()).thenReturn("测试流程");
        when(workflow.start(any(), eq(ADMIN), anyList(), any())).thenReturn(new ChatWorkflow.Reply("完成", Map.of()));
        ChatModel model = mock(ChatModel.class);
        AssistantMessage ask = AssistantMessage.builder().toolCalls(List.of(new AssistantMessage.ToolCall("Q", "function",
                "ask_user", "{\"question\":\"是否启动？\",\"confirmWorkflowStart\":true}"))).build();
        AssistantMessage start = AssistantMessage.builder().toolCalls(List.of(new AssistantMessage.ToolCall("S", "function",
                "start_workflow", "{}"))).build();
        AssistantMessage followUp = AssistantMessage.builder().toolCalls(List.of(new AssistantMessage.ToolCall(
                "follow", "function", "ask_user", "{\"question\":\"哪周？\"}"))).build();
        when(model.stream(any(Prompt.class))).thenReturn(output(followUp), output(followUp), output(ask), output(start));
        Instant beforeFirstAnswer;
        WorkflowFeedback invitation;
        try (ConfigurableApplicationContext app = database.startApp()) {
            Saver saver = app.getBean(PostgresSaver.class);
            ReactAgent.Builder agent = new ReactAgent.Builder().model(model).workflow(workflow).saver(saver);
            agent.build().stream(IDENTITY, "测试任务", "launch", Map.of(), null, Runnable::run).blockLast();
            beforeFirstAnswer = Instant.now();
            for (String reply : List.of("启动","本周")) {
                PendingQuestion follow = saver.snapshot(IDENTITY, "launch", true).orElseThrow().getPendingQuestion();
                agent.build().stream(IDENTITY, reply, "launch", Map.of(),
                        new WorkflowFeedback(follow.interruptionId(), follow.toolCallId(), reply), Runnable::run).blockLast();
            }
            CheckpointState.SystemState saved = app.getBean(CheckpointSaver.class)
                    .getLatestCompleted(ADMIN, "launch").orElseThrow().state().system();
            assertThat(saved.workflow()).isEmpty();
            assertThat(saved.chatPending().toolCallId()).isEqualTo("Q");
            assertThat(saved.chatPending().workflowInvitation()).isTrue();
            assertThat(saved.chatPending().options()).containsExactly("启动", "不启动");
            invitation = new WorkflowFeedback(saved.chatPending().interruptionId(), "Q", "启动");
        }
        try (ConfigurableApplicationContext app = database.startApp()) {
            Saver saver = app.getBean(PostgresSaver.class);
            ReactAgent.Builder agent = new ReactAgent.Builder().model(model).workflow(workflow).saver(saver);
            assertThatThrownBy(() -> agent.build().stream(IDENTITY, "启动", "launch", Map.of(),
                    new WorkflowFeedback(invitation.interruptionId(), "follow", "启动"), Runnable::run))
                    .isInstanceOf(StaleWorkflowFeedbackException.class);
            agent.build().stream(IDENTITY, "启动", "launch", Map.of(), invitation, Runnable::run).blockLast();
            ArgumentCaptor<Prompt> prompts = ArgumentCaptor.forClass(Prompt.class);
            verify(model, times(4)).stream(prompts.capture());
            assertThat(prompts.getAllValues()).extracting(prompt -> ((ToolCallingChatOptions) prompt.getOptions())
                    .getToolCallbacks().stream().anyMatch(tool -> "start_workflow".equals(tool.getToolDefinition().name())))
                    .containsExactly(false, false, false, true);
            verify(workflow).start(argThat(r -> r.question().equals("测试任务") && !r.askedAt().isAfter(beforeFirstAnswer)
                            && r.confirmation().equals("启动")),
                    eq(ADMIN), anyList(), any());
            assertThat(saver.snapshot(IDENTITY, "launch", true).orElseThrow().getPendingQuestion()).isNull();
        }
    }

    @Test
    void declinedOrUnselectedInvitationsContinueChatWithoutStart() {
        ChatWorkflow workflow = mock(ChatWorkflow.class);
        when(workflow.description()).thenReturn("分析");
        AssistantMessage invitation = AssistantMessage.builder().toolCalls(List.of(new AssistantMessage.ToolCall("Q",
                "function", "ask_user", "{\"question\":\"是否启动？\",\"confirmWorkflowStart\":true,\"options\":[\"同意\"]}"))).build();
        try (ConfigurableApplicationContext app = database.startApp()) {
            Saver saver = app.getBean(PostgresSaver.class);
            record Reply(String session, String message, String selectedOption) {}
            for (Reply reply : List.of(new Reply("decline", "不启动", "不启动"), new Reply("typed", "启动", null),
                    new Reply("mismatch", "不启动", "启动"))) {
                ChatModel model = mock(ChatModel.class);
                when(model.stream(any(Prompt.class))).thenReturn(output(invitation), output(new AssistantMessage("继续聊天")));
                ReactAgent.Builder agent = new ReactAgent.Builder().model(model).workflow(workflow).saver(saver);
                PendingQuestion pending = agent.build().stream(IDENTITY, "请分析", reply.session(), Map.of(), null, Runnable::run)
                        .blockLast().getPendingQuestion();
                assertThat(pending.workflowInvitation()).isTrue();
                assertThat(pending.options()).containsExactly("启动", "不启动");
                AgentEvent completed = agent.build().stream(IDENTITY, reply.message(), reply.session(), Map.of(),
                        new WorkflowFeedback(pending.interruptionId(), pending.toolCallId(), reply.selectedOption()), Runnable::run).blockLast();
                assertThat(completed.getText()).isEqualTo("继续聊天");
                assertThat(completed.getPendingQuestion()).isNull();
                ArgumentCaptor<Prompt> prompts = ArgumentCaptor.forClass(Prompt.class);
                verify(model, times(2)).stream(prompts.capture());
                assertThat(((ToolCallingChatOptions) prompts.getValue().getOptions()).getToolCallbacks())
                        .noneMatch(tool -> "start_workflow".equals(tool.getToolDefinition().name()));
            }
            verify(workflow, never()).start(any(), any(), any(), any());
        }
    }

    @Test
    void replacingTheInvitedWorkflowDoesNotOfferOrExecuteStart() {
        ChatWorkflow workflow = mock(ChatWorkflow.class);
        when(workflow.description()).thenReturn("流程 A");
        ChatModel model = mock(ChatModel.class);
        AssistantMessage ask = AssistantMessage.builder().toolCalls(List.of(new AssistantMessage.ToolCall("Q", "function",
                "ask_user", "{\"question\":\"启动 A？\",\"confirmWorkflowStart\":true}"))).build();
        AssistantMessage unsolicitedStart = AssistantMessage.builder().toolCalls(List.of(
                new AssistantMessage.ToolCall("S", "function", "start_workflow", "{}"))).build();
        when(model.stream(any(Prompt.class))).thenReturn(output(ask), output(unsolicitedStart));
        try (ConfigurableApplicationContext app = database.startApp()) {
            Saver saver = app.getBean(PostgresSaver.class);
            ReactAgent.Builder agent = new ReactAgent.Builder().model(model).workflow(workflow).saver(saver);
            PendingQuestion pending = agent.build().stream(IDENTITY, "开始", "replace", Map.of(), null, Runnable::run)
                    .blockLast().getPendingQuestion();
            when(workflow.description()).thenReturn("流程 B");
            AgentEvent rejected = agent.build().stream(IDENTITY, "启动", "replace", Map.of(),
                    new WorkflowFeedback(pending.interruptionId(), pending.toolCallId(), "启动"), Runnable::run).blockLast();
            assertThat(rejected.getType()).isEqualTo(AgentEventTypeEnum.ERROR);
            verify(workflow, never()).start(any(), any(), any(), any());
            ArgumentCaptor<Prompt> prompts = ArgumentCaptor.forClass(Prompt.class);
            verify(model, times(2)).stream(prompts.capture());
            assertThat(((ToolCallingChatOptions) prompts.getValue().getOptions()).getToolCallbacks())
                    .noneMatch(tool -> "start_workflow".equals(tool.getToolDefinition().name()));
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
