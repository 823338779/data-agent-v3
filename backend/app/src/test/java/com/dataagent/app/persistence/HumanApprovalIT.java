package com.dataagent.app.persistence;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.app.PostgresSaver;
import com.dataagent.runtime.persistence.Saver;

import com.dataagent.runtime.agent.ReactAgent;
import com.dataagent.runtime.toolexecutor.AgentToolCallingManager;
import com.dataagent.runtime.workflow.HumanInTheLoopHook;
import com.dataagent.runtime.workflow.ChatWorkflow;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import com.dataagent.model.workflow.PendingQuestion;
import com.dataagent.runtime.workflow.StaleWorkflowFeedbackException;
import com.dataagent.model.workflow.WorkflowFeedback;
import com.dataagent.model.workflow.WorkflowFeedback.Decision;
import com.dataagent.model.workflow.WorkflowFeedback.Result;
import java.util.ArrayList;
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
import reactor.core.publisher.Flux;

import static com.dataagent.app.persistence.PostgresTestDatabase.ADMIN;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class HumanApprovalIT {
    private static final AccountIdentity IDENTITY = new AccountIdentity(ADMIN);
    @RegisterExtension
    final PostgresTestDatabase database = new PostgresTestDatabase();

    @Test
    void resumesMixedDecisionsOnOriginalCallsAfterRestart() {
        ChatModel model = mock(ChatModel.class);
        List<String> executed = new ArrayList<>();
        ToolCallback write = new ToolCallback() {
            public ToolDefinition getToolDefinition() { return ToolDefinition.builder().name("write").description("write").inputSchema("{}").build(); }
            public String call(String arguments) { executed.add(arguments); return arguments; }
        };
        AgentToolCallingManager manager = new AgentToolCallingManager.Builder().tools(write).build();
        HumanInTheLoopHook hook = new HumanInTheLoopHook(Map.of("write", List.of(Result.APPROVED, Result.EDITED, Result.REJECTED)));
        AssistantMessage batch = AssistantMessage.builder().toolCalls(List.of(call("a", 1), call("b", 2), call("c", 3))).build();
        when(model.stream(any(Prompt.class))).thenReturn(output(batch));
        PendingQuestion pending;
        try (ConfigurableApplicationContext app = database.startApp()) {
            Saver saver = app.getBean(PostgresSaver.class);
            new ReactAgent.Builder().hooks(hook).model(model).saver(saver).agentToolCallingManager(manager).build()
                    .stream(IDENTITY, "开始", "approval", Map.of(), null, Runnable::run).blockLast();
            pending = saver.snapshot(IDENTITY, "approval", true).orElseThrow().getPendingQuestion();
            assertThat(pending.reviews()).extracting(PendingQuestion.Review::toolCallId).containsExactly("a", "b", "c");
            assertThat(executed).isEmpty();
        }
        try (ConfigurableApplicationContext app = database.startApp()) {
            Saver saver = app.getBean(PostgresSaver.class);
            assertThat(saver.snapshot(IDENTITY, "approval", true).orElseThrow().getPendingQuestion()).isEqualTo(pending);
            WorkflowFeedback feedback = new WorkflowFeedback(pending.interruptionId(), pending.toolCallId(), List.of(
                    new Decision("c", "write", Result.REJECTED, null, "取消第三项"),
                    new Decision("b", "write", Result.EDITED, "{\"n\":4}", null),
                    new Decision("a", "write", Result.APPROVED, null, null)));
            when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
                Prompt prompt = invocation.getArgument(0);
                List<Message> messages = prompt.getInstructions();
                AssistantMessage original = (AssistantMessage) messages.get(messages.size() - 2);
                assertThat(original.getToolCalls()).extracting(AssistantMessage.ToolCall::arguments)
                        .containsExactly("{\"n\":1}", "{\"n\":4}", "{\"n\":3}");
                ToolResponseMessage result = (ToolResponseMessage) messages.get(messages.size() - 1);
                assertThat(result.getResults()).extracting(r -> r.id()).containsExactly("a", "b", "c");
                assertThat(result.getResults().get(2).isError()).isTrue();
                assertThat(result.getResponses().get(2).responseData()).contains("取消第三项");
                return output(new AssistantMessage("完成"));
            });
            new ReactAgent.Builder().model(model).saver(saver).agentToolCallingManager(manager).build()
                    .stream(IDENTITY, "已审核", "approval", Map.of(), feedback, Runnable::run).blockLast();
            assertThat(executed).containsExactly("{\"n\":1}", "{\"n\":4}");
            assertThat(saver.snapshot(IDENTITY, "approval", true).orElseThrow().getPendingQuestion()).isNull();
            assertThatThrownBy(() -> saver.begin(IDENTITY, "approval", new UserMessage("重放"), feedback, true))
                    .isInstanceOf(StaleWorkflowFeedbackException.class);
        }
    }

    @Test
    void startToolReviewKeepsTheOriginalChatConfirmation() {
        ChatWorkflow workflow = mock(ChatWorkflow.class);
        when(workflow.description()).thenReturn("测试流程");
        when(workflow.start(any(), eq(ADMIN), anyList(), any())).thenReturn(new ChatWorkflow.Reply("完成", Map.of()));
        ChatModel model = mock(ChatModel.class);
        AssistantMessage ask = AssistantMessage.builder().toolCalls(List.of(new AssistantMessage.ToolCall("Q", "function",
                "ask_user", "{\"question\":\"是否启动？\",\"confirmWorkflowStart\":true}"))).build();
        AssistantMessage start = AssistantMessage.builder().toolCalls(List.of(new AssistantMessage.ToolCall("S", "function",
                "start_workflow", "{}"))).build();
        when(model.stream(any(Prompt.class))).thenReturn(output(ask), output(start));
        HumanInTheLoopHook hook = new HumanInTheLoopHook(Map.of("start_workflow", List.of(Result.APPROVED, Result.REJECTED)));
        try (ConfigurableApplicationContext app = database.startApp()) {
            Saver saver = app.getBean(PostgresSaver.class);
            ReactAgent.Builder agent = new ReactAgent.Builder().model(model).workflow(workflow).hooks(hook).saver(saver);
            agent.build().stream(IDENTITY, "测试任务", "launch", Map.of(), null, Runnable::run).blockLast();
            PendingQuestion first = saver.snapshot(IDENTITY, "launch", true).orElseThrow().getPendingQuestion();
            agent.build().stream(IDENTITY, "提交答复", "launch", Map.of(), new WorkflowFeedback(first.interruptionId(), "Q",
                    List.of(new Decision("Q", "ask_user", Result.RESPONDED, null, "同意启动"))), Runnable::run).blockLast();
            PendingQuestion approval = saver.snapshot(IDENTITY, "launch", true).orElseThrow().getPendingQuestion();
            assertThat(approval.reviews()).singleElement().satisfies(r -> assertThat(r.toolName()).isEqualTo("start_workflow"));
            verify(workflow, never()).start(any(), any(), any(), any());
            agent.build().stream(IDENTITY, "审批", "launch", Map.of(), new WorkflowFeedback(approval.interruptionId(), "S",
                    List.of(new Decision("S", "start_workflow", Result.APPROVED, null, null))), Runnable::run).blockLast();
            verify(workflow).start(argThat(r -> r.question().equals("测试任务") && r.confirmation().equals("同意启动")),
                    eq(ADMIN), anyList(), any());
            assertThat(saver.snapshot(IDENTITY, "launch", true).orElseThrow().getPendingQuestion()).isNull();
        }
    }

    private static AssistantMessage.ToolCall call(String id, int n) {
        return new AssistantMessage.ToolCall(id, "function", "write", "{\"n\":" + n + "}");
    }

    private static Flux<ChatResponse> output(AssistantMessage message) {
        return Flux.just(new ChatResponse(List.of(new Generation(message))));
    }
}
