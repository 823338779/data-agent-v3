package com.dataagent.app.persistence;

import com.dataagent.model.persistence.CheckpointState;

import com.dataagent.model.account.AccountIdentity;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import static com.dataagent.app.persistence.PostgresTestDatabase.ADMIN;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ParentChildCheckpointIT {
    private static final AccountIdentity IDENTITY = new AccountIdentity(ADMIN);
    @RegisterExtension
    final PostgresTestDatabase database = new PostgresTestDatabase();

    @Test
    void missingWorkflowDropsOnlyItsResumeStateAndPreservesChatHistory() {
        try (ConfigurableApplicationContext app = database.startApp()) {
            PostgresSaver store = app.getBean(PostgresSaver.class);
            for (Map<String, String> cursor : List.of(Map.of("nextNode", "node"),
                    Map.of("nextNode", ChatWorkflow.CHAT_WAIT, "startWorkflow", "removed"),
                    Map.of("nextNode", ChatWorkflow.CHAT_WAIT, "requestedWorkflow", "removed"))) {
                String session = java.util.UUID.randomUUID().toString();
                UserMessage original = new UserMessage("原始消息");
                RunStartContext run = store.begin(IDENTITY, session, original, null, true);
                Map<String, Object> checkpoint = new HashMap<>(cursor);
                checkpoint.put("pendingQuestion", Map.of("interruptionId", "I", "toolCallId", "K", "question", "继续？"));
                store.finishCompleted(IDENTITY, run.getRunId(), 1, 1, CheckpointState.fromLegacy(Map.of("workflow", checkpoint, "messages", List.of(original))),
                        new AssistantMessage("继续？"));
                ConversationSnapshot history = store.snapshot(IDENTITY, session, false).orElseThrow();
                assertThat(history.getPendingQuestion()).isNull();
                assertThat(history.getRuns()).hasSize(1);
                assertThatThrownBy(() -> store.begin(IDENTITY, session, new UserMessage("旧回复"), new WorkflowFeedback("I", "K"), false))
                        .isInstanceOf(StaleWorkflowFeedbackException.class);
                assertThat(store.snapshot(IDENTITY, session, true).orElseThrow().getPendingQuestion()).isNotNull();
                RunStartContext next = store.begin(IDENTITY, session, new UserMessage("继续聊天"), null, false);
                assertThat(next.getState().system().workflow()).isEmpty();
                assertThat(next.getState().system().messages().get(0).getText())
                        .isEqualTo("原始消息");
                store.finishCompleted(IDENTITY, next.getRunId(), 1, 1, next.getState(), new AssistantMessage("好的"));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void publishesTypedChildTranscriptAndRequiresMatchingFeedback(boolean legacy) {
        try (var app = database.startApp()) {
            Saver saver = app.getBean(PostgresSaver.class);
            var question = new UserMessage("分析");
            RunStartContext run = saver.begin(IDENTITY, "sales", question, null, true);
            var ask = new AssistantMessage.ToolCall("K7", "function", "ask_user", "{\"question\":\"和哪周比？\"}");
            var assistant = AssistantMessage.builder().toolCalls(List.of(ask)).build();
            var pending = Map.of("interruptionId", "I1", "toolCallId", "K7", "question", "和哪周比？", "options", List.of());
            var ref = Map.of("childThreadId", "A", "childCheckpointId", "C1");
            var child = Map.of("childThreadId", "A", "childCheckpointId", "C1", "messages", List.of(assistant),
                    "agentName", "analyze", "cursor", "settleToolBatch", "iteration", 1, "interruption",
                    Map.of("interruptionId", "I1", "toolCallId", "K7", "toolName", "ask_user",
                            "allowedDecisions", List.of("RESPONDED"), "arguments", ask.arguments(), "position", 0));
            var workflow = Map.of("nextNode", "analyze", "childRef", ref, "child", child, "pendingQuestion", pending);
            Map<String, Object> business = legacy ? Map.of("report", "销售", "version", 2, "system", "业务旧键")
                    : Map.of("report", "销售", "messages", "业务备注", "workflow", "业务分类", "modelIteration", 99);
            saver.finishCompleted(IDENTITY, run.getRunId(), 1, 1,
                    new CheckpointState(new CheckpointState.SystemState(List.of(question), workflow), business),
                    new AssistantMessage("和哪周比？"));
            if (legacy) {
                app.getBean(JdbcTemplate.class).update("""
                        UPDATE chat_checkpoint
                        SET state_data = (state_data -> 'system') || (state_data -> 'businessData')
                            || '{"modelIteration":9}'::jsonb
                        WHERE session_id='sales'
                        """);
            }
        }
        try (var app = database.startApp()) {
            var checkpoint = app.getBean(CheckpointSaver.class).getLatestCompleted(ADMIN, "sales").orElseThrow();
            assertThat(checkpoint.state().businessData()).containsEntry("report", "销售");
            if (legacy) {
                assertThat(checkpoint.state().businessData()).containsEntry("version", 2)
                        .containsEntry("system", "业务旧键").doesNotContainKey("modelIteration");
            } else {
                assertThat(checkpoint.state().businessData()).containsEntry("workflow", "业务分类")
                        .containsEntry("messages", "业务备注").containsEntry("modelIteration", 99);
            }
            Map<String, Object> workflow = checkpoint.state().system().workflow();
            var child = (Map<?, ?>) workflow.get("child");
            var messages = (List<?>) child.get("messages");
            assertThat(messages.get(0)).isInstanceOfSatisfying(AssistantMessage.class,
                    m -> assertThat(m.getToolCalls().get(0).id()).isEqualTo("K7"));
            Saver saver = app.getBean(PostgresSaver.class);
            assertThatThrownBy(() -> saver.begin(IDENTITY, "sales", new UserMessage("过期页面没有问题标识"), null, true))
                    .hasMessageContaining("问题");
            assertThat(saver.snapshot(IDENTITY, "sales", true).orElseThrow().getRuns()).hasSize(1);
            var feedback = new WorkflowFeedback("I1", "K7");
            RunStartContext run = saver.begin(IDENTITY, "sales", new UserMessage("退出分析"), feedback, true);
            var terminal = Map.<String, Object>of("messages", List.of(), "workflow",
                    Map.of("nextNode", "__end__", "status", "CANCELLED"));
            var tx = new TransactionTemplate(app.getBean(PlatformTransactionManager.class));
            tx.executeWithoutResult(status -> {
                saver.finishCompleted(IDENTITY, run.getRunId(), 1, 1, CheckpointState.fromLegacy(terminal), new AssistantMessage("已退出本次分析"));
                status.setRollbackOnly();
            });
            saver.finishIncomplete(IDENTITY, run.getRunId(), ConversationRunStatus.FAILED, "提交失败", 1, 1, null);
            assertThat(app.getBean(CheckpointSaver.class).getLatestCompleted(ADMIN, "sales")).contains(checkpoint);
            ConversationSnapshot history = saver.snapshot(IDENTITY, "sales", true).orElseThrow();
            assertThat(history.getPendingQuestion().matches(feedback)).isTrue();
            assertThat(history.getRuns()).flatExtracting(ConversationRun::getMessages)
                    .noneMatch(message -> "已退出本次分析".equals(message.getText()));
            RunStartContext retry = saver.begin(IDENTITY, "sales", new UserMessage("退出分析"), feedback, true);
            saver.finishCompleted(IDENTITY, retry.getRunId(), 1, 1, CheckpointState.fromLegacy(terminal), new AssistantMessage("已退出本次分析"));
            assertThatThrownBy(() -> saver.begin(IDENTITY, "sales", new UserMessage("旧回复"), feedback, true)).hasMessageContaining("问题");
        }
    }
}
