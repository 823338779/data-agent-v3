package com.dataagent.app.persistence;

import com.dataagent.app.PostgresSaver;
import com.dataagent.model.account.AccountFailure;
import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.QuestionReply;
import com.dataagent.model.persistence.CheckpointState;
import com.dataagent.model.persistence.ConversationRunStatus;
import com.dataagent.model.persistence.RunStartContext;
import com.dataagent.model.workflow.WorkflowBinding;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.model.workflow.WorkflowSnapshot.Pending;
import com.dataagent.model.workflow.WorkflowSnapshot.ReactFrame;
import com.dataagent.model.workflow.WorkflowSnapshot.WaitKind;
import com.dataagent.runtime.persistence.ActiveConversationRunException;
import com.dataagent.runtime.toolexecutor.StaleQuestionReplyException;
import com.dataagent.runtime.workflow.WorkflowGraph;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WorkflowCheckpointIT {
    private static final AccountIdentity USER = new AccountIdentity(PostgresTestDatabase.ADMIN);
    private static final UserMessage REQUEST = new UserMessage("按门店和天统计退款");
    private static final PendingQuestion QUESTION = new PendingQuestion("Q1", "T1", "退款归属哪一天？", List.of());
    private static final QuestionReply REPLY = new QuestionReply("Q1", "T1");

    @RegisterExtension
    final PostgresTestDatabase database = new PostgresTestDatabase();

    @Test
    void restoresTheOriginalVisitAndClaimsTheBatchOnce() {
        String session = "restart";
        String owner;
        WorkflowBinding original;
        try (ConfigurableApplicationContext app = database.startApp()) {
            PostgresSaver saver = app.getBean(PostgresSaver.class);
            owner = saver.begin(USER, session, REQUEST, null).getRunId();
            original = saver.startWorkflow(USER, session, owner, initial());
            saver.finishWorkflow(USER, owner, original, waiting(original.snapshot()), publicState(), 1, 1,
                    new AssistantMessage(QUESTION.question()));
        }
        try (ConfigurableApplicationContext app = database.startApp()) {
            PostgresSaver saver = app.getBean(PostgresSaver.class);
            JdbcTemplate jdbc = app.getBean(JdbcTemplate.class);
            assertThat(saver.snapshot(USER, session).orElseThrow().getPendingQuestion()).isEqualTo(QUESTION);
            assertThat(saver.snapshot(USER, session).orElseThrow().getRuns().get(0).getMessages())
                    .extracting(Message::getText).containsExactly(REQUEST.getText(), QUESTION.question());
            assertThatThrownBy(() -> saver.begin(USER, "wrong-session", REQUEST, REPLY))
                    .isInstanceOf(StaleQuestionReplyException.class);
            UUID another = UUID.randomUUID();
            jdbc.update("INSERT INTO user_account(user_id,username,password_hash) VALUES (?, 'other', ?)",
                    another, PostgresTestDatabase.TEST_HASH);
            assertThatThrownBy(() -> saver.begin(new AccountIdentity(another), session, REQUEST, REPLY))
                    .isInstanceOf(AccountFailure.class);
            assertThatThrownBy(() -> saver.begin(new AccountIdentity(another), "other-session", REQUEST, REPLY))
                    .isInstanceOf(StaleQuestionReplyException.class);
            CountDownLatch start = new CountDownLatch(1);
            List<CompletableFuture<RunStartContext>> attempts = java.util.stream.IntStream.range(0, 2)
                    .mapToObj(i -> CompletableFuture.supplyAsync(() -> {
                        try {
                            start.await();
                            return saver.begin(USER, session, new UserMessage("退款发生日"), REPLY);
                        } catch (ActiveConversationRunException | StaleQuestionReplyException rejected) {
                            return null;
                        } catch (InterruptedException interrupted) {
                            throw new IllegalStateException(interrupted);
                        }
                    })).toList();
            start.countDown();
            List<RunStartContext> accepted = attempts.stream().map(CompletableFuture::join)
                    .filter(java.util.Objects::nonNull).toList();
            assertThat(accepted).hasSize(1);
            RunStartContext next = accepted.get(0);
            WorkflowBinding claimed = next.getWorkflow();
            assertThat(claimed.instanceId()).isEqualTo(original.instanceId());
            assertThat(claimed.snapshot().visitId()).isEqualTo(original.snapshot().visitId());
            assertThat(claimed.snapshot().definitionVersion()).isEqualTo(7);
            assertThat(claimed.snapshot().data()).isEqualTo(original.snapshot().data());
            assertThat(claimed.snapshot().activeReact().iterations()).isEqualTo(3);
            assertThat(claimed.snapshot().answer().text()).isEqualTo("退款发生日");
            AssistantMessage batch = (AssistantMessage) claimed.snapshot().activeReact().messages().get(1);
            assertThat(batch.getToolCalls()).extracting(AssistantMessage.ToolCall::id).containsExactly("T1", "T2");
            assertThat(batch.getMetadata().get("runtime.allowedToolNames")).isEqualTo(List.of("ask_user", "git_read"));
            assertThatThrownBy(() -> saver.advanceWorkflow(USER, owner, original, initial()))
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> saver.advanceWorkflow(USER, next.getRunId(), original, initial()))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(saver.snapshot(USER, session).orElseThrow().getPendingQuestion()).isNull();
            assertThat(saver.snapshot(USER, session).orElseThrow().getRuns()).hasSize(2);
            WorkflowSnapshot end = WorkflowSnapshot.start("dbt-modeling", 7, WorkflowGraph.END, Map.of());
            saver.finishWorkflow(USER, next.getRunId(), claimed, end, publicState(), 1, 1, new AssistantMessage("完成"));
            assertThat(saver.snapshot(USER, session).orElseThrow().getRuns().get(1).getRunStatus())
                    .isEqualTo(ConversationRunStatus.COMPLETED);
            assertThat(jdbc.queryForObject("SELECT status FROM workflow_instance WHERE instance_id=?", String.class,
                    claimed.instanceId())).isEqualTo("COMPLETED");
            assertThatThrownBy(() -> saver.begin(USER, session, REQUEST, REPLY)).isInstanceOf(StaleQuestionReplyException.class);
            assertThat(saver.begin(USER, session, REQUEST, null).getWorkflow()).isNull();
        }
    }

    @Test
    void rejectedResumeRestoresTheQuestionAndDraftAtomically() {
        try (ConfigurableApplicationContext app = database.startApp()) {
            PostgresSaver saver = app.getBean(PostgresSaver.class);
            JdbcTemplate jdbc = app.getBean(JdbcTemplate.class);
            String session = "scope-changed";
            String run = saver.begin(USER, session, REQUEST, null).getRunId();
            WorkflowBinding original = saver.startWorkflow(USER, session, run, initial());
            WorkflowSnapshot pending = waiting(original.snapshot());
            saver.finishWorkflow(USER, run, original, pending, publicState(), 1, 1, new AssistantMessage(QUESTION.question()));
            RunStartContext resumed = saver.begin(USER, session, new UserMessage("退款日"), REPLY);

            jdbc.execute("ALTER TABLE chat_run ADD CONSTRAINT reject_scope_failure CHECK (status <> 'FAILED')");
            assertThatThrownBy(() -> saver.rejectWorkflowResume(USER, resumed.getRunId(), resumed.getWorkflow(), "新建会话"))
                    .isInstanceOf(DataIntegrityViolationException.class);
            assertThat(saver.snapshot(USER, session).orElseThrow().getPendingQuestion()).isNull();
            assertThat(jdbc.queryForObject("SELECT status FROM workflow_instance WHERE instance_id=?", String.class,
                    original.instanceId())).isEqualTo("RUNNING");
            jdbc.execute("ALTER TABLE chat_run DROP CONSTRAINT reject_scope_failure");

            saver.rejectWorkflowResume(USER, resumed.getRunId(), resumed.getWorkflow(), "工具已撤下，请新建会话");
            assertThat(saver.snapshot(USER, session).orElseThrow().getPendingQuestion()).isEqualTo(QUESTION);
            assertThat(saver.snapshot(USER, session).orElseThrow().getRuns().get(1).getRunStatus())
                    .isEqualTo(ConversationRunStatus.FAILED);
            assertThat(jdbc.queryForObject("SELECT status FROM workflow_instance WHERE instance_id=?", String.class,
                    original.instanceId())).isEqualTo("WAITING");
            RunStartContext retry = saver.begin(USER, session, new UserMessage("重新回答"), REPLY);
            assertThat(retry.getWorkflow().snapshot().withAnswer(null)).isEqualTo(pending);
            assertThat(retry.getWorkflow().snapshot().answer().text()).isEqualTo("重新回答");
        }
    }

    @Test
    void marksFailedWorkflowAndRunTogether() {
        try (ConfigurableApplicationContext app = database.startApp()) {
            PostgresSaver saver = app.getBean(PostgresSaver.class);
            JdbcTemplate jdbc = app.getBean(JdbcTemplate.class);
            String run = saver.begin(USER, "failed", REQUEST, null).getRunId();
            WorkflowBinding binding = saver.startWorkflow(USER, "failed", run, initial());
            jdbc.execute("ALTER TABLE chat_run ADD CONSTRAINT reject_test_failure CHECK (status <> 'FAILED')");
            assertThatThrownBy(() -> saver.finishIncomplete(USER, run, ConversationRunStatus.FAILED, "失败", 1, 1, null))
                    .isInstanceOf(DataIntegrityViolationException.class);
            assertThat(jdbc.queryForObject("SELECT status FROM workflow_instance WHERE instance_id=?", String.class,
                    binding.instanceId())).isEqualTo("RUNNING");
            jdbc.execute("ALTER TABLE chat_run DROP CONSTRAINT reject_test_failure");
            saver.finishIncomplete(USER, run, ConversationRunStatus.FAILED, "失败", 1, 1, null);
            assertThat(jdbc.queryForObject("SELECT status FROM workflow_instance WHERE instance_id=?", String.class,
                    binding.instanceId())).isEqualTo("FAILED");
            assertThat(saver.snapshot(USER, "failed").orElseThrow().getRuns().get(0).getRunStatus())
                    .isEqualTo(ConversationRunStatus.FAILED);
        }
    }

    @Test
    void interruptsExecutingVisitsOnRestart() {
        try (ConfigurableApplicationContext app = database.startApp()) {
            PostgresSaver saver = app.getBean(PostgresSaver.class);
            String executing = saver.begin(USER, "executing", REQUEST, null).getRunId();
            saver.startWorkflow(USER, "executing", executing, initial());
        }
        try (ConfigurableApplicationContext app = database.startApp()) {
            PostgresSaver saver = app.getBean(PostgresSaver.class);
            assertThat(saver.snapshot(USER, "executing").orElseThrow().getRuns().get(0).getRunStatus())
                    .isEqualTo(ConversationRunStatus.INTERRUPTED);
            assertThat(saver.snapshot(USER, "executing").orElseThrow().getPendingQuestion()).isNull();
            assertThat(app.getBean(JdbcTemplate.class).queryForObject(
                    "SELECT status FROM workflow_instance WHERE session_id='executing'", String.class)).isEqualTo("INTERRUPTED");
        }
    }

    @Test
    void rollsBackPublicQuestionAndWorkflowTogetherAndClearsWaitingSessions() {
        try (ConfigurableApplicationContext app = database.startApp()) {
            JdbcTemplate jdbc = app.getBean(JdbcTemplate.class);
            PostgresSaver saver = app.getBean(PostgresSaver.class);
            String session = "atomic";
            String run = saver.begin(USER, session, REQUEST, null).getRunId();
            WorkflowBinding original = saver.startWorkflow(USER, session, run, initial());
            jdbc.execute("ALTER TABLE chat_checkpoint ADD CONSTRAINT reject_workflow_test CHECK (session_id <> 'atomic')");
            assertThatThrownBy(() -> saver.finishWorkflow(USER, run, original, waiting(original.snapshot()),
                    publicState(), 1, 1, new AssistantMessage(QUESTION.question())))
                    .isInstanceOf(DataIntegrityViolationException.class);
            assertThat(saver.snapshot(USER, session).orElseThrow().getPendingQuestion()).isNull();
            assertThat(saver.snapshot(USER, session).orElseThrow().getRuns().get(0).getMessages()).hasSize(1);
            jdbc.execute("ALTER TABLE chat_checkpoint DROP CONSTRAINT reject_workflow_test");
            saver.finishWorkflow(USER, run, original, waiting(original.snapshot()), publicState(), 1, 1,
                    new AssistantMessage(QUESTION.question()));
            saver.clear(USER, session);
            assertThat(saver.begin(USER, session, REQUEST, null).getWorkflow()).isNull();
            assertThat(jdbc.queryForObject("SELECT is_deleted FROM workflow_instance", Boolean.class)).isTrue();
        }
    }

    private static WorkflowSnapshot initial() {
        return WorkflowSnapshot.start("dbt-modeling", 7, "plan", Map.of("request", REQUEST.getText()));
    }

    private static WorkflowSnapshot waiting(WorkflowSnapshot initial) {
        AssistantMessage batch = AssistantMessage.builder().toolCalls(List.of(
                new AssistantMessage.ToolCall("T1", "function", "ask_user", "{}"),
                new AssistantMessage.ToolCall("T2", "function", "git_read", "{}")))
                .properties(Map.of("runtime.allowedToolNames", List.of("ask_user", "git_read"))).build();
        ReactFrame frame = new ReactFrame(initial.visitId(), "planner", List.of(REQUEST, batch), 3);
        return new WorkflowSnapshot(initial.definition(), initial.definitionVersion(), initial.node(), initial.visitId(),
                initial.data(), frame, new Pending(WaitKind.REACT_TOOL, "planner", QUESTION), null);
    }

    private static CheckpointState publicState() {
        return new CheckpointState(new CheckpointState.SystemState(List.of(REQUEST,
                new AssistantMessage(QUESTION.question())), QUESTION), Map.of());
    }
}
