package com.datagent.session;

import static org.assertj.core.api.Assertions.*;
import java.util.*;
import java.util.concurrent.*;

import com.datagent.exception.SessionException;
import com.datagent.persistence.SessionStore;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import com.datagent.model.Message;

@SpringBootTest
class SessionStoreIntegrationTest extends PostgresTest {
    private static final String AGENT_KEY = "general";
    private static final String INSERT_UNBOUND = "INSERT INTO agent_session(id, agent_key) VALUES (?, ?)";
    private static final String CHANGE_ENVIRONMENT = "UPDATE agent_session SET environment_id = ? WHERE id = ?";
    private static final String LEGACY_BUILD = "UPDATE agent_run SET asset_build_id = ? WHERE id = ?";
    private static final String LEGACY_CHECKPOINT = "UPDATE agent_context_checkpoint SET format_version = 1 WHERE session_id = ?";
    private static final String LEGACY_QUESTION = "解释旧口径", LEGACY_ANSWER = "旧回执及其衍生回答包含内部 Git 来源";
    @Autowired
    SessionStore store;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactions;

    @Test void onlyCompletedRunPublishesGraphCheckpoint() {
        String session = store.createSession(AGENT_KEY, ENVIRONMENT_ID);
        String run = store.beginRun(session, AGENT_KEY);
        String checkpoint = UUID.randomUUID().toString();
        store.commitGraphReply(run, Message.assistant(AGENT_KEY, List.of()), null, null, checkpoint);
        String next = store.beginRun(session, AGENT_KEY);
        assertThat(store.graphRun(next).checkpointId()).isEqualTo(checkpoint);
        store.fail(next, AGENT_KEY);
        assertThatThrownBy(() -> store.commitGraphReply(next, Message.assistant(AGENT_KEY, List.of()),
                null, null, UUID.randomUUID().toString())).isInstanceOf(IllegalStateException.class);
        assertThat(store.graphRun(store.beginRun(session, AGENT_KEY)).checkpointId()).isEqualTo(checkpoint);
    }

    @Test void databaseRequiresEnvironmentAndPreservesOriginalBinding() {
        // 直接 SQL 也必须携带环境，创建后不能替换环境。
        assertThatThrownBy(() -> jdbc.update(INSERT_UNBOUND, UUID.randomUUID().toString(), AGENT_KEY))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        String session = store.createSession(AGENT_KEY, ENVIRONMENT_ID);
        assertThatThrownBy(() -> jdbc.update(CHANGE_ENVIRONMENT, UUID.randomUUID(), session))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        assertThat(store.snapshot(session).environmentId()).isEqualTo(ENVIRONMENT_ID);
    }

    @Test void legacyAssetRepliesAndMixedSummariesStayOutOfModelHistory() {
        String session = store.createSession(AGENT_KEY, ENVIRONMENT_ID);
        UUID build = UUID.randomUUID();
        // 按旧版本格式写入工具回答和压缩摘要，模拟升级已有的会话。
        String previous = store.beginRun(session, LEGACY_QUESTION);
        store.finish(previous, Message.assistant(LEGACY_ANSWER, List.of()));
        jdbc.update(LEGACY_BUILD, build, previous);
        String indirect = store.beginRun(session, LEGACY_QUESTION);
        store.finishWithContext(indirect, Message.assistant(LEGACY_ANSWER, List.of()), new SessionStore.Checkpoint(1, LEGACY_ANSWER, build));
        jdbc.update(LEGACY_BUILD, build, indirect);
        jdbc.update(LEGACY_CHECKPOINT, session);
        // 模型只看到用户原问题；界面历史仍有完整回答。
        SessionStore.ContextInput next = store.context(store.beginRun(session, LEGACY_QUESTION));
        assertThat(next.checkpoint()).isNull();
        assertThat(next.history()).hasSize(2).allSatisfy(run ->
                assertThat(run.messages()).containsExactly(Message.user(LEGACY_QUESTION)));
        assertThat(store.snapshot(session).runs().getFirst().messages().getLast().content()).isEqualTo(LEGACY_ANSWER);
    }

    @Test void schemaContainsConversationTables() {
        assertThat(jdbc.queryForObject("select count(*) from information_schema.tables where table_schema=current_schema() and table_name in ('agent_run','agent_session','agent_message','agent_context_checkpoint')", Integer.class)).isEqualTo(4);
    }

    @Test void onlyOneConcurrentSenderAcquiresSession() throws Exception {
        String id = store.createSession(AGENT_KEY, ENVIRONMENT_ID);
        CyclicBarrier ready = new CyclicBarrier(2);
        Callable<Boolean> send = () -> {
            ready.await();
            try { store.beginRun(id, "hello"); return true; }
            catch (SessionException busy) {
                assertThat(busy.reason()).isEqualTo(SessionException.Reason.ACTIVE_RUN);
                return false;
            }
        };
        try (ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<Boolean> first = workers.submit(send);
            Future<Boolean> second = workers.submit(send);
            assertThat(List.of(first.get(), second.get())).containsExactlyInAnyOrder(true, false);
        }
        List<SessionStore.RunView> runs = store.snapshot(id).runs();
        assertThat(runs).hasSize(1);
        assertThat(runs.getFirst().messages()).hasSize(1);
        store.fail(runs.getFirst().id(), "finished test");
    }

    @Test void checkpointNeverReplacesOriginalMessagesAndHistoryIsSessionScoped() {
        String session = store.createSession(AGENT_KEY, ENVIRONMENT_ID);
        String previous = store.beginRun(session, "仅统计已支付订单");
        store.finish(previous, Message.assistant("确认口径", List.of()));

        String folded = store.beginRun(session, "继续");
        store.finishWithContext(folded, Message.assistant("已继续", List.of()),
                new SessionStore.Checkpoint(1, "已确认只统计已支付订单"));
        String active = store.beginRun(session, "回查");
        assertThat(store.context(active).checkpoint().throughTurn()).isEqualTo(1);
        assertThat(store.context(active).history()).extracting(SessionStore.RunView::turnNo).containsExactly(2);
        assertThat(store.snapshot(session).runs().getFirst().messages().getFirst().content()).isEqualTo("仅统计已支付订单");

        String other = store.createSession(AGENT_KEY, ENVIRONMENT_ID);
        String otherRun = store.beginRun(other, "另一个会话");
        assertThat(store.context(otherRun).history()).isEmpty();
        assertThat(store.context(otherRun).checkpoint()).isNull();
        store.fail(otherRun, "结束验证");
        store.recover();

        String resumed = store.beginRun(session, "服务重启后继续");
        assertThat(store.context(resumed).checkpoint().throughTurn()).isEqualTo(1);
        assertThat(store.context(resumed).history()).extracting(SessionStore.RunView::turnNo).containsExactly(2);
        store.fail(resumed, "结束验证");
    }

    @Test void acceptanceUsesRunOwnershipAndStableId() throws Exception {
        String session = store.createSession(AGENT_KEY, ENVIRONMENT_ID);
        String run = store.beginRun(session, "首问");
        UUID key = UUID.randomUUID();
        CyclicBarrier ready = new CyclicBarrier(2);
        Callable<SessionStore.SteerAcceptance> submit = () -> {
            ready.await(5, TimeUnit.SECONDS);
            return store.acceptSteer(session, run, key, "  保留原文  ");
        };
        try (ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<SessionStore.SteerAcceptance> first = workers.submit(submit);
            Future<SessionStore.SteerAcceptance> second = workers.submit(submit);
            assertThat(List.of(first.get(5, TimeUnit.SECONDS).created(), second.get(5, TimeUnit.SECONDS).created()))
                    .containsExactlyInAnyOrder(true, false);
        }
        assertThat(store.snapshot(session).runs().getFirst().steers()).hasSize(1);
        assertThatThrownBy(() -> store.acceptSteer(store.createSession(AGENT_KEY, ENVIRONMENT_ID), run, key, "  保留原文  "))
                .isInstanceOfSatisfying(SessionException.class,
                        wrong -> assertThat(wrong.reason()).isEqualTo(SessionException.Reason.NOT_FOUND));
        assertSteerCode(() -> store.acceptSteer(session, run, key, "更改"), SessionStore.ID_REUSED, null);
        assertThat(store.drainSteers(run, false).incorporated().getFirst().messageSeq()).isEqualTo(1);
        store.commitTextReply(run, Message.assistant("完成", List.of()), null);
        SessionStore.SteerReceipt again = store.acceptSteer(session, run, key, "  保留原文  ").receipt();
        assertThat(again.runStatus()).isEqualTo(SessionStore.SUCCEEDED);
        assertThat(again.message()).isEqualTo("  保留原文  ");
        assertThat(again.messageSeq()).isEqualTo(1);
        assertSteerCode(() -> store.acceptSteer(session, run, UUID.randomUUID(), "太晚"),
                SessionStore.STEER_CLOSED, SessionStore.TERMINAL);
    }

    @Test void rejectsUtf8LimitsWithoutChargingRetries() {
        String session = store.createSession(AGENT_KEY, ENVIRONMENT_ID);
        String run = store.beginRun(session, "首问");
        UUID key = UUID.randomUUID();
        String exact = "字".repeat(682) + "ab";
        assertThat(store.acceptSteer(session, run, key, exact).created()).isTrue();
        assertSteerCode(() -> store.acceptSteer(session, run, UUID.randomUUID(), exact + "c"),
                SessionStore.STEER_LIMIT, null);
        for (int i = 0; i < 3; i++) store.acceptSteer(session, run, UUID.randomUUID(), exact);
        assertSteerCode(() -> store.acceptSteer(session, run, UUID.randomUUID(), "a"), SessionStore.STEER_LIMIT, null);
        assertThat(store.acceptSteer(session, run, key, exact).created()).isFalse();
        store.fail(run, "结束");
        String byCount = store.beginRun(session, "首问");
        for (int i = 0; i < 8; i++) store.acceptSteer(session, byCount, UUID.randomUUID(), "a");
        assertSteerCode(() -> store.acceptSteer(session, byCount, UUID.randomUUID(), "a"), SessionStore.STEER_LIMIT, null);
        store.fail(byCount, "结束");
    }

    @Test void drainWritesInFifoAndRollsBackOnReceiptUpdateFailure() {
        String session = store.createSession(AGENT_KEY, ENVIRONMENT_ID);
        String run = store.beginRun(session, "首问");
        store.acceptSteer(session, run, UUID.randomUUID(), "一");
        store.acceptSteer(session, run, UUID.randomUUID(), "二");
        // 故障发生在第二条的回填，第一条及两条原文写入均须回滚。
        jdbc.execute("ALTER TABLE agent_run_steer ADD CONSTRAINT steer_test_fail_second CHECK (message <> '二' OR message_seq IS NULL) NOT VALID");
        try {
            assertThatThrownBy(() -> store.drainSteers(run, false)).isInstanceOf(RuntimeException.class);
            SessionStore.RunView unchanged = store.snapshot(session).runs().getFirst();
            assertThat(unchanged.messages()).hasSize(1);
            assertThat(unchanged.steers()).allMatch(row -> row.messageSeq() == null);
        } finally {
            jdbc.execute("ALTER TABLE agent_run_steer DROP CONSTRAINT steer_test_fail_second");
        }
        List<SessionStore.SteerReceipt> drained = store.drainSteers(run, false).incorporated();
        assertThat(drained).extracting(SessionStore.SteerReceipt::message).containsExactly("一", "二");
        assertThat(drained).extracting(SessionStore.SteerReceipt::messageSeq).containsExactly(1, 2);
        store.recover();
        SessionStore.RunView ended = store.snapshot(session).runs().getFirst();
        assertThat(ended.steers()).extracting(SessionStore.SteerReceipt::messageSeq).containsExactly(1, 2);
    }

    @Test void closeAndLastDrainSerializeAgainstAcceptance() throws Exception {
        for (boolean limit : List.of(false, true)) {
            for (boolean receiveFirst : List.of(false, true)) {
                String session = store.createSession(AGENT_KEY, ENVIRONMENT_ID);
                String run = store.beginRun(session, "首问");
                Runnable receive = () -> store.acceptSteer(session, run, UUID.randomUUID(), "补充");
                Runnable boundary = () -> {
                    if (limit) {
                        assertThat(store.drainSteers(run, true).incorporated()).hasSize(receiveFirst ? 1 : 0);
                    } else {
                        assertThat(store.commitTextReply(run, Message.assistant("原回答", List.of()), null).terminal())
                                .isEqualTo(!receiveFirst);
                    }
                };
                Runnable firstAction = receiveFirst ? receive : boundary;
                Runnable secondAction = receiveFirst ? boundary : () -> assertSteerCode(receive,
                        SessionStore.STEER_CLOSED, limit ? SessionStore.LIMIT : SessionStore.TERMINAL);
                // 外层事务故意延迟第一方提交，第二方只能在同一行锁后观察结果。
                CountDownLatch holding = new CountDownLatch(1);
                CountDownLatch attempting = new CountDownLatch(1);
                try (ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor()) {
                    Future<?> first = workers.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(tx -> {
                        firstAction.run();
                        holding.countDown();
                        await(attempting);
                    }));
                    Future<?> second = workers.submit(() -> {
                        await(holding);
                        attempting.countDown();
                        secondAction.run();
                    });
                    first.get(8, TimeUnit.SECONDS);
                    second.get(8, TimeUnit.SECONDS);
                }
                SessionStore.RunView view = store.snapshot(session).runs().getFirst();
                assertThat(view.steers()).hasSize(receiveFirst ? 1 : 0);
                if (limit || receiveFirst) {
                    assertThat(store.snapshot(session).activeRunId()).isEqualTo(run);
                    store.fail(run, "结束");
                }
            }
        }
    }

    @Test void recoverLeavesUnreadReceiptUnchanged() {
        String session = store.createSession(AGENT_KEY, ENVIRONMENT_ID);
        String run = store.beginRun(session, "首问");
        UUID key = UUID.randomUUID();
        store.acceptSteer(session, run, key, "尚未纳入的补充");
        store.recover();
        SessionStore.SteerReceipt recovered = store.acceptSteer(session, run, key, "尚未纳入的补充").receipt();
        assertThat(recovered.runStatus()).isEqualTo(SessionStore.FAILED);
        assertThat(recovered.messageSeq()).isNull();
        assertThat(store.snapshot(session).runs().getFirst().messages()).hasSize(1);
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
    }

    private static void assertSteerCode(Runnable action, String code, String reason) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(SessionStore.SteerRejected.class, error -> {
            assertThat(error.getCode()).isEqualTo(code);
            assertThat(error.getReason()).isEqualTo(reason);
        });
    }

    @Test void recoversInterruptedRunBeforeAcceptingRequests() {
        String id = store.createSession(AGENT_KEY, ENVIRONMENT_ID);
        for (int i = 0; i < 11; i++) {
            String run = store.beginRun(id, "question " + i);
            store.finish(run, Message.assistant("answer " + i, List.of()));
        }
        String broken = store.beginRun(id, "interrupted");
        store.append(broken, Message.assistant("", List.of(new Message.ToolCall("orphan", "current_time", "{}"))));
        store.recover();
        SessionStore.Snapshot snapshot = store.snapshot(id);
        assertThat(snapshot.activeRunId()).isNull();
        assertThat(snapshot.runs().getLast().status()).isEqualTo("FAILED");
        String next = store.beginRun(id, "next");
        SessionStore.ContextInput history = store.context(next);
        assertThat(history.history()).hasSize(11);
        assertThat(history.history().getFirst().messages().getFirst().content()).isEqualTo("question 0");
        assertThat(history.user().content()).isEqualTo("next");
        store.fail(next, "finished test");
    }
}
