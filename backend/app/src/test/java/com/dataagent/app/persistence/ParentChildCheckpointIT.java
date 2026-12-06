package com.dataagent.app.persistence;

import com.dataagent.model.persistence.ConversationRun;
import com.dataagent.model.persistence.ConversationRunStatus;
import com.dataagent.model.persistence.ConversationSnapshot;
import com.dataagent.model.persistence.RunStartContext;
import com.dataagent.app.PostgresSaver;
import com.dataagent.runtime.persistence.CheckpointSaver;
import com.dataagent.runtime.persistence.Saver;

import java.util.List;
import java.util.Map;
import java.util.HashMap;
import com.dataagent.runtime.workflow.ChatWorkflow;
import com.dataagent.runtime.workflow.StaleWorkflowFeedbackException;
import org.springframework.context.ConfigurableApplicationContext;
import com.dataagent.model.workflow.WorkflowFeedback;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import static com.dataagent.app.persistence.PostgresTestDatabase.ADMIN;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ParentChildCheckpointIT {
    @RegisterExtension
    final PostgresTestDatabase database = new PostgresTestDatabase();

    @Test
    void missingWorkflowDropsOnlyItsResumeStateAndPreservesChatHistory() {
        try (ConfigurableApplicationContext app = database.startApp()) {
            PostgresSaver store = app.getBean(PostgresSaver.class);
            Saver previous = store.forUser(ADMIN);
            Saver chat = store.forUser(ADMIN, false);
            for (Map<String, String> cursor : List.of(Map.of("nextNode", "node"),
                    Map.of("nextNode", ChatWorkflow.CHAT_WAIT, "startWorkflow", "removed"),
                    Map.of("nextNode", ChatWorkflow.CHAT_WAIT, "requestedWorkflow", "removed"))) {
                String session = java.util.UUID.randomUUID().toString();
                UserMessage original = new UserMessage("原始消息");
                RunStartContext run = previous.begin(session, original);
                Map<String, Object> checkpoint = new HashMap<>(cursor);
                checkpoint.put("pendingQuestion", Map.of("interruptionId", "I", "toolCallId", "K", "question", "继续？"));
                previous.finishCompleted(run.getRunId(), 1, 1, Map.of("workflow", checkpoint, "messages", List.of(original)),
                        new AssistantMessage("继续？"));
                ConversationSnapshot history = chat.snapshot(session).orElseThrow();
                assertThat(history.getPendingQuestion()).isNull();
                assertThat(history.getRuns()).hasSize(1);
                assertThatThrownBy(() -> chat.begin(session, new UserMessage("旧回复"), new WorkflowFeedback("I", "K")))
                        .isInstanceOf(StaleWorkflowFeedbackException.class);
                assertThat(previous.snapshot(session).orElseThrow().getPendingQuestion()).isNotNull();
                RunStartContext next = chat.begin(session, new UserMessage("继续聊天"));
                assertThat(next.getState()).doesNotContainKey("workflow");
                assertThat(((org.springframework.ai.chat.messages.Message) ((List<?>) next.getState().get("messages")).get(0)).getText())
                        .isEqualTo("原始消息");
                chat.finishCompleted(next.getRunId(), 1, 1, next.getState(), new AssistantMessage("好的"));
            }
        }
    }

    @Test
    void publishesTypedChildTranscriptAndRequiresMatchingFeedback() {
        try (var app = database.startApp()) {
            var saver = app.getBean(PostgresSaver.class).forUser(ADMIN);
            var question = new UserMessage("分析");
            var run = saver.begin("sales", question);
            var ask = new AssistantMessage.ToolCall("K7", "function", "ask_user", "{\"question\":\"和哪周比？\"}");
            var assistant = AssistantMessage.builder().toolCalls(List.of(ask)).build();
            var pending = Map.of("interruptionId", "I1", "toolCallId", "K7", "question", "和哪周比？", "options", List.of());
            var ref = Map.of("childThreadId", "A", "childCheckpointId", "C1");
            var child = Map.of("childThreadId", "A", "childCheckpointId", "C1", "messages", List.of(assistant),
                    "agentName", "analyze", "cursor", "settleToolBatch", "iteration", 1, "interruption",
                    Map.of("interruptionId", "I1", "toolCallId", "K7", "toolName", "ask_user",
                            "allowedDecisions", List.of("RESPONDED"), "arguments", ask.arguments(), "position", 0));
            var workflow = Map.of("nextNode", "analyze", "childRef", ref, "child", child, "pendingQuestion", pending);
            saver.finishCompleted(run.getRunId(), 1, 1, Map.of("workflow", workflow, "messages", List.of(question)),
                    new AssistantMessage("和哪周比？"));
        }
        try (var app = database.startApp()) {
            var checkpoint = app.getBean(CheckpointSaver.class).getLatestCompleted(ADMIN, "sales").orElseThrow();
            var workflow = (Map<?, ?>) checkpoint.state().get("workflow");
            var child = (Map<?, ?>) workflow.get("child");
            var messages = (List<?>) child.get("messages");
            assertThat(messages.get(0)).isInstanceOfSatisfying(AssistantMessage.class,
                    m -> assertThat(m.getToolCalls().get(0).id()).isEqualTo("K7"));
            var saver = app.getBean(PostgresSaver.class).forUser(ADMIN);
            assertThatThrownBy(() -> saver.begin("sales", new UserMessage("过期页面没有问题标识")))
                    .hasMessageContaining("问题");
            assertThat(saver.snapshot("sales").orElseThrow().getRuns()).hasSize(1);
            var feedback = new WorkflowFeedback("I1", "K7");
            var run = saver.begin("sales", new UserMessage("退出分析"), feedback);
            var terminal = Map.<String, Object>of("messages", List.of(), "workflow",
                    Map.of("nextNode", "__end__", "status", "CANCELLED"));
            var tx = new TransactionTemplate(app.getBean(PlatformTransactionManager.class));
            tx.executeWithoutResult(status -> {
                saver.finishCompleted(run.getRunId(), 1, 1, terminal, new AssistantMessage("已退出本次分析"));
                status.setRollbackOnly();
            });
            saver.finishIncomplete(run.getRunId(), ConversationRunStatus.FAILED, "提交失败", 1, 1, null);
            assertThat(app.getBean(CheckpointSaver.class).getLatestCompleted(ADMIN, "sales")).contains(checkpoint);
            var history = saver.snapshot("sales").orElseThrow();
            assertThat(history.getPendingQuestion().matches(feedback)).isTrue();
            assertThat(history.getRuns()).flatExtracting(ConversationRun::getMessages)
                    .noneMatch(message -> "已退出本次分析".equals(message.getText()));
            var retry = saver.begin("sales", new UserMessage("退出分析"), feedback);
            saver.finishCompleted(retry.getRunId(), 1, 1, terminal, new AssistantMessage("已退出本次分析"));
            assertThatThrownBy(() -> saver.begin("sales", new UserMessage("旧回复"), feedback)).hasMessageContaining("问题");
        }
    }
}
