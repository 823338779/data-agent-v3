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
import com.datagent.persistence.SessionMessage;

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

    @Test void onlyCompletedRunPublishesGraphCheckpoint() {
        String session = store.createSession(AGENT_KEY, ENVIRONMENT_ID);
        String run = store.beginRun(session, AGENT_KEY);
        String checkpoint = UUID.randomUUID().toString();
        store.commitGraphReply(run, SessionMessage.assistant(AGENT_KEY, List.of()), null, null, checkpoint);
        String next = store.beginRun(session, AGENT_KEY);
        assertThat(store.graphRun(next).checkpointId()).isEqualTo(checkpoint);
        store.fail(next, AGENT_KEY);
        assertThatThrownBy(() -> store.commitGraphReply(next, SessionMessage.assistant(AGENT_KEY, List.of()),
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
        store.finish(previous, SessionMessage.assistant(LEGACY_ANSWER, List.of()));
        jdbc.update(LEGACY_BUILD, build, previous);
        String indirect = store.beginRun(session, LEGACY_QUESTION);
        store.finishWithContext(indirect, SessionMessage.assistant(LEGACY_ANSWER, List.of()), new SessionStore.Checkpoint(1, LEGACY_ANSWER, build));
        jdbc.update(LEGACY_BUILD, build, indirect);
        jdbc.update(LEGACY_CHECKPOINT, session);
        // 模型只看到用户原问题；界面历史仍有完整回答。
        SessionStore.ContextInput next = store.context(store.beginRun(session, LEGACY_QUESTION));
        assertThat(next.checkpoint()).isNull();
        assertThat(next.history()).hasSize(2).allSatisfy(run ->
                assertThat(run.messages()).containsExactly(SessionMessage.user(LEGACY_QUESTION)));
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
        store.finish(previous, SessionMessage.assistant("确认口径", List.of()));

        String folded = store.beginRun(session, "继续");
        store.finishWithContext(folded, SessionMessage.assistant("已继续", List.of()),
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

    @Test void invalidSummaryRollsBackFinalAnswerAndCheckpointPublication() {
        String session = store.createSession(AGENT_KEY, ENVIRONMENT_ID);
        String previous = store.beginRun(session, AGENT_KEY);
        SessionMessage reply = SessionMessage.assistant(AGENT_KEY, List.of());
        String published = UUID.randomUUID().toString();
        assertThat(store.commitGraphReply(previous, reply, null, null, published)).isOne();

        // 故意使用当前轮作为历史摘要边界，使最终回答、图引用与成功状态一起回滚。
        String run = store.beginRun(session, LEGACY_QUESTION);
        String replacement = UUID.randomUUID().toString();
        SessionStore.Checkpoint invalid = new SessionStore.Checkpoint(2, LEGACY_ANSWER);
        assertThatThrownBy(() -> store.commitGraphReply(run, reply, invalid, null, replacement))
                .isInstanceOf(IllegalArgumentException.class);
        SessionStore.Snapshot snapshot = store.snapshot(session);
        assertThat(snapshot.activeRunId()).isEqualTo(run);
        assertThat(snapshot.runs().getLast().status()).isEqualTo(SessionStore.RUNNING);
        assertThat(snapshot.runs().getLast().messages()).containsExactly(SessionMessage.user(LEGACY_QUESTION));
        assertThat(store.graphRun(run).checkpointId()).isEqualTo(published);

        // 使用有效摘要重新提交，同一轮只能发布一次回答。
        SessionStore.Checkpoint valid = new SessionStore.Checkpoint(1, LEGACY_ANSWER);
        assertThat(store.commitGraphReply(run, reply, valid, null, replacement)).isOne();
        assertThatThrownBy(() -> store.commitGraphReply(run, reply, valid, null, replacement))
                .isInstanceOf(IllegalStateException.class);
        assertThat(store.snapshot(session).activeRunId()).isNull();
        assertThat(store.snapshot(session).runs().getLast().messages()).containsExactly(SessionMessage.user(LEGACY_QUESTION), reply);
        String next = store.beginRun(session, AGENT_KEY);
        assertThat(store.graphRun(next).checkpointId()).isEqualTo(replacement);
        assertThat(store.context(next).checkpoint()).isEqualTo(valid);
        store.fail(next, AGENT_KEY);
    }

    @Test void recoversInterruptedRunBeforeAcceptingRequests() {
        String id = store.createSession(AGENT_KEY, ENVIRONMENT_ID);
        for (int i = 0; i < 11; i++) {
            String run = store.beginRun(id, "question " + i);
            store.finish(run, SessionMessage.assistant("answer " + i, List.of()));
        }
        String broken = store.beginRun(id, "interrupted");
        store.append(broken, SessionMessage.assistant("", List.of(new SessionMessage.ToolCall("orphan", "current_time", "{}"))));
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
