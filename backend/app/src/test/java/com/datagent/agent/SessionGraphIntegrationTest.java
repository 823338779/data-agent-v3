package com.datagent.agent;

import com.datagent.persistence.SessionMessage;
import com.datagent.persistence.SessionStore;
import com.datagent.persistence.SessionStore.Checkpoint;
import com.datagent.persistence.SessionStore.ContextInput;
import com.datagent.persistence.SessionStore.GraphRun;
import com.datagent.session.PostgresTest;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;
import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
class SessionGraphIntegrationTest extends PostgresTest {
    private static final String AGENT = "general", QUESTION = "问题", ANSWER = "成功回答", FAILED = "失败候选";
    private static final String SUMMARY = "第一轮摘要";
    private static final String EARLIER_USER_MESSAGE = "历史上已接纳的另一条用户消息";
    private static final String OLD_GRAPH_FIELDS = """
            UPDATE agent_run SET graph_turn = jsonb_set(graph_turn, '{initialHistory,0}',
                (graph_turn #> '{initialHistory,0}') || '{"canSteer":false,"steers":[]}'::jsonb)
            WHERE id = ?
            """;

    @Test void restoresPublishedParentAndCanReplayBeforeSummary(@Autowired SessionStore store,
            @Autowired DataSource source, @Autowired ObjectMapper json) {
        SessionGraph graph = new SessionGraph(source, json);
        String session = store.createSession(AGENT, ENVIRONMENT_ID);
        SessionMessage reply = SessionMessage.assistant(ANSWER, List.of());
        UUID build = UUID.randomUUID();
        // 已成功的旧轮次在第一次发布时导入一次，保存摘要时也保留全文以便重新核验构建。
        String original = store.beginRun(session, QUESTION);
        store.append(original, SessionMessage.user(EARLIER_USER_MESSAGE));
        store.commitGraphReply(original, reply, null, build, null);
        GraphRun second = store.graphRun(store.beginRun(session, QUESTION));
        Checkpoint summary = new Checkpoint(1, SUMMARY, build);
        ContextInput originalHistory = store.context(second.runId(), false);
        List<SessionMessage> messages = List.of(second.user(), reply);
        String checkpoint = graph.save(second, originalHistory, messages, summary, build);
        assertThat(graph.save(second, originalHistory, messages, summary, build)).isEqualTo(checkpoint);
        store.commitGraphReply(second.runId(), reply, summary, build, checkpoint);
        // 模拟升级前已发布的检查点，旧界面字段和既有消息不能妨碍重启后读取。
        assertThat(new JdbcTemplate(source).update(OLD_GRAPH_FIELDS, second.runId())).isEqualTo(1);

        // 写入候选后模拟实例退出，本次终态为失败；下一次运行仍引用上一成功版本。
        GraphRun failed = store.graphRun(store.beginRun(session, FAILED));
        ContextInput previous = graph.history(failed, () -> { throw new AssertionError(); });
        graph.save(failed, previous, List.of(failed.user(), reply), summary, build);
        store.fail(failed.runId(), FAILED);
        GraphRun next = store.graphRun(store.beginRun(session, QUESTION));
        SessionGraph restarted = new SessionGraph(source, json);
        ContextInput compact = restarted.history(next, () -> { throw new AssertionError(); });
        assertThat(next.checkpointId()).isEqualTo(checkpoint);
        assertThat(compact.checkpoint()).isEqualTo(summary);
        assertThat(compact.history()).extracting(SessionStore.RunView::id).containsExactly(second.runId());
        ContextInput full = restarted.history(next, () -> { throw new AssertionError(); }, false);
        assertThat(full.checkpoint()).isNull();
        assertThat(full.history()).extracting(SessionStore.RunView::id).containsExactly(original, second.runId());
        assertThat(full.history().getFirst().messages()).containsExactly(SessionMessage.user(QUESTION), SessionMessage.user(EARLIER_USER_MESSAGE), reply);
        assertThat(full.assetBuilds()).containsEntry(1, build).containsEntry(2, build);
        assertThat(full.environmentId()).isEqualTo(ENVIRONMENT_ID);
    }
}
