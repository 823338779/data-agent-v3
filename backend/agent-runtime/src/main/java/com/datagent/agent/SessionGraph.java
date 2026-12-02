package com.datagent.agent;

import com.datagent.persistence.SessionMessage;
import com.datagent.persistence.SessionStore;
import com.datagent.persistence.SessionStore.Checkpoint;
import com.datagent.persistence.SessionStore.ContextInput;
import com.datagent.persistence.SessionStore.GraphRun;
import com.datagent.persistence.SessionStore.RunView;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/** 保存和恢复已成功发布的会话检查点。 */
@Component
public class SessionGraph {
    private static final String SAVE = """
            UPDATE agent_run r SET graph_turn = candidate.payload
            FROM agent_session s CROSS JOIN (SELECT cast(? AS jsonb) AS payload) candidate
            WHERE r.id = ? AND r.session_id = ? AND r.status = 'RUNNING'
              AND s.id = r.session_id AND s.active_run_id = r.id
              AND s.graph_checkpoint_id IS NOT DISTINCT FROM cast(? AS text)
              AND (r.graph_turn IS NULL OR r.graph_turn = candidate.payload)
            """;
    private static final String LOAD = """
            WITH RECURSIVE history AS (
                SELECT id, session_id, turn_no, graph_turn, started_at, ended_at,
                       CASE WHEN ? THEN coalesce((graph_turn #>> '{summary,throughTurn}')::int, 0)
                            ELSE 0 END AS through_turn
                FROM agent_run
                WHERE session_id = ? AND id = ? AND status = 'SUCCEEDED'
                  AND graph_turn IS NOT NULL AND turn_no < ?
                UNION ALL
                SELECT p.id, p.session_id, p.turn_no, p.graph_turn, p.started_at, p.ended_at, h.through_turn
                FROM history h JOIN agent_run p ON p.session_id = h.session_id
                  AND p.id = h.graph_turn ->> 'parent'
                  AND p.turn_no < h.turn_no AND p.turn_no > h.through_turn
                WHERE p.status = 'SUCCEEDED' AND p.graph_turn IS NOT NULL
            )
            SELECT id, turn_no, graph_turn, started_at, ended_at FROM history ORDER BY turn_no
            """;

    /** 按会话和检查点定位原始轮次，参与调用方的数据库事务。 */
    private final JdbcTemplate jdbc;
    /** 图增量的 JSON 编解码器，与消息持久化使用同一套映射。 */
    private final ObjectMapper json;

    public SessionGraph(DataSource dataSource, ObjectMapper json) {
        this.jdbc = new JdbcTemplate(dataSource);
        this.json = json;
    }

    /** 首次接管旧会话时使用调用方提供的历史，以后只恢复已发布的图。 */
    ContextInput history(GraphRun run, Supplier<ContextInput> legacy) {
        return history(run, legacy, true);
    }

    ContextInput history(GraphRun run, Supplier<ContextInput> legacy, boolean useSummary) {
        if (run.checkpointId() == null) return legacy.get();
        // 父边和首节点均校验会话归属和终态，同时按摘要边界裁剪数据库读取。
        List<StoredTurn> turns = jdbc.query(LOAD, (row, index) -> {
            Delta delta = json.readValue(row.getString(3), Delta.class);
            RunView view = new RunView(row.getString(1), row.getInt(2), SessionStore.SUCCEEDED, null,
                    row.getTimestamp(4).toInstant(), row.getTimestamp(5).toInstant(), delta.messages());
            return new StoredTurn(view, delta);
        }, useSummary, run.sessionId(), run.checkpointId(), run.turn());
        if (turns.isEmpty()) throw new IllegalStateException("找不到本会话已发布的图检查点");

        // 首个检查点可携带一次性导入的历史；所有消息与构建标识使用原轮号配对。
        Checkpoint summary = useSummary ? turns.getLast().delta().summary() : null;
        int through = summary == null ? 0 : summary.throughTurn();
        Delta oldest = turns.getFirst().delta();
        List<RunView> history = new ArrayList<>();
        Map<Integer, UUID> builds = new HashMap<>();
        for (RunView previous : oldest.initialHistory()) {
            if (previous.turnNo() <= through) continue;
            history.add(previous);
            UUID build = oldest.initialBuilds().get(previous.turnNo());
            if (build != null) builds.put(previous.turnNo(), build);
        }
        for (StoredTurn previous : turns) {
            history.add(previous.view());
            if (previous.delta().build() != null) builds.put(previous.view().turnNo(), previous.delta().build());
        }
        return new ContextInput(run.turn(), run.user(), summary, List.copyOf(history), run.environmentId(), Map.copyOf(builds));
    }

    /** 先写入本轮候选，随后由 SessionStore 在完成回答的事务内发布运行主键。 */
    String save(GraphRun run, ContextInput base, List<SessionMessage> current, Checkpoint summary, UUID assetBuildId) {
        boolean first = run.checkpointId() == null;
        Delta delta = new Delta(run.checkpointId(), current, summary, assetBuildId,
                first ? base.history() : List.of(), first ? base.assetBuilds() : Map.of());
        String payload = json.writeValueAsString(delta);
        if (jdbc.update(SAVE, payload, run.runId(), run.sessionId(), run.checkpointId()) != 1) {
            throw new IllegalStateException("本轮已失去会话归属或其图检查点已改变");
        }
        return run.runId();
    }

    /** 数据库中每个已发布轮次保存一份增量，不重复存储其祖先消息。 */
    private record Delta(/** 已发布的上轮运行主键。 */ String parent,
                         /** 本轮原始消息，包括工具调用、结果和最终回答。 */ List<SessionMessage> messages,
                         /** 截至本轮生效的已完成历史摘要。 */ Checkpoint summary,
                         /** 本轮回答使用的资产构建。 */ UUID build,
                         /** 接管旧会话时导入的成功轮次。 */ List<RunView> initialHistory,
                         /** 导入轮次对应的资产构建。 */ Map<Integer, UUID> initialBuilds) {}

    private record StoredTurn(/** 由运行元数据重建的历史轮次。 */ RunView view,
                              /** 该轮持久化的增量。 */ Delta delta) {}
}
