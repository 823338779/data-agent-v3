package com.dataagent.persistence.service;

import com.alibaba.fastjson2.JSONObject;
import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.persistence.ConversationRunStatus;
import com.dataagent.model.workflow.WorkflowBinding;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.model.workflow.WorkflowSnapshot.Answer;
import com.dataagent.model.workflow.WorkflowSnapshot.ReactFrame;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;
import java.util.UUID;

/** 保存一个实例的唯一执行现场，执行权同时受账号、Run 和版本约束。 */
@Service
public class WorkflowStore {
    private final JdbcTemplate jdbc;

    public WorkflowStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    public WorkflowBinding start(AccountIdentity identity, String sessionId, String runId, WorkflowSnapshot initial) {
        // 启动生成独立工作流实例；工作流实例跨回复保持不变，拥有它的 Run 可以变化。
        String instanceId = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO workflow_instance(instance_id,user_id,session_id,owner_run_id,definition,definition_version,status,checkpoint)
                VALUES (?,?,?,?,?,?,'RUNNING',CAST(? AS jsonb))
                """, instanceId, identity.userId(), sessionId, runId, initial.definitionName(), initial.definitionVersion(), encode(initial));
        bind(identity.userId(), sessionId, runId, instanceId);
        return new WorkflowBinding(instanceId, 0, initial);
    }

    // 受理事务用行锁领取等待实例，避免两个回复都拿到执行权。
    public Optional<WorkflowBinding> waiting(UUID userId, String sessionId) {
        return jdbc.query("""
                SELECT * FROM workflow_instance WHERE user_id=? AND session_id=? AND status='WAITING'
                    AND NOT is_deleted FOR UPDATE
                """, this::decode, userId, sessionId).stream().findFirst();
    }

    // 历史接口只投影 WAITING 实例的待答问题，不读取公开接口不需要的内部帧。
    public Optional<PendingQuestion> publicQuestion(UUID userId, String sessionId) {
        return jdbc.query("""
                SELECT checkpoint->'pending' FROM workflow_instance
                WHERE user_id=? AND session_id=? AND status='WAITING' AND NOT is_deleted
                """, (row, index) -> CheckpointJson.readObject(row.getString(1)).to(PendingQuestion.class),
                userId, sessionId).stream().findFirst();
    }

    @Transactional
    public WorkflowBinding claim(UUID userId, String sessionId, String runId, WorkflowBinding waiting, Answer answer) {
        // 领取保留原节点和访问；在同一写入里记录答复并切换拥有它的 Run。
        WorkflowSnapshot claimed = waiting.snapshot().withAnswer(answer);
        int changed = jdbc.update("""
                UPDATE workflow_instance SET owner_run_id=?, status='RUNNING', version=version+1, checkpoint=CAST(? AS jsonb)
                WHERE instance_id=? AND user_id=? AND session_id=? AND version=? AND status='WAITING' AND NOT is_deleted
                """, runId, encode(claimed), waiting.instanceId(), userId, sessionId, waiting.version());
        requireOwnership(changed);
        // 新聊天 Run 指向同一个实例，而不是从图的入口新建工作流。
        bind(userId, sessionId, runId, waiting.instanceId());
        return new WorkflowBinding(waiting.instanceId(), waiting.version() + 1, claimed);
    }

    private void bind(UUID userId, String sessionId, String runId, String instanceId) {
        requireOwnership(jdbc.update("""
                UPDATE chat_run SET workflow_instance_id=? WHERE user_id=? AND session_id=? AND run_id=?
                    AND status='RUNNING' AND workflow_instance_id IS NULL AND NOT is_deleted
                """, instanceId, userId, sessionId, runId));
    }

    public WorkflowBinding advance(AccountIdentity identity, String runId, WorkflowBinding current, WorkflowSnapshot next) {
        return save(identity, runId, current, next, "RUNNING");
    }

    public void finish(AccountIdentity identity, String runId, WorkflowBinding current, WorkflowSnapshot next) {
        save(identity, runId, current, next, next.pending() == null ? "COMPLETED" : "WAITING");
    }

    // 更新同时比对账号、拥有者、实例、定义和旧版本；过期运行不能覆盖新快照。
    private WorkflowBinding save(AccountIdentity identity, String runId, WorkflowBinding current, WorkflowSnapshot next, String status) {
        int changed = jdbc.update("""
                UPDATE workflow_instance SET checkpoint=CAST(? AS jsonb), version=version+1, status=?
                WHERE user_id=? AND owner_run_id=? AND version=? AND instance_id=? AND definition=? AND definition_version=?
                    AND status='RUNNING' AND NOT is_deleted
                """, encode(next), status, identity.userId(), runId, current.version(), current.instanceId(),
                next.definitionName(), next.definitionVersion());
        requireOwnership(changed);
        // 后续推进必须使用提交后返回的新版本。
        return new WorkflowBinding(current.instanceId(), current.version() + 1, next);
    }

    public void finishIncomplete(UUID userId, String runId, ConversationRunStatus runStatus) {
        String status = runStatus == ConversationRunStatus.ITERATION_LIMIT ? runStatus.name() : "FAILED";
        jdbc.update("""
                UPDATE workflow_instance SET status=?, version=version+1
                WHERE user_id=? AND owner_run_id=? AND status='RUNNING' AND NOT is_deleted
                """, status, userId, runId);
    }

    // 冷启动只把原来运行中的实例标为中断，不重放外部操作；等待实例保留。
    public void interruptActive() {
        jdbc.update("UPDATE workflow_instance SET status='INTERRUPTED',version=version+1 WHERE status='RUNNING' AND NOT is_deleted");
    }

    private static void requireOwnership(int changed) {
        if (changed != 1) throw new IllegalStateException("工作流版本或执行权已经变化");
    }

    private static String encode(WorkflowSnapshot snapshot) {
        // 业务数据、节点帧和待答信息一起保存，不把临时工具上下文写进去。
        ReactFrame frame = snapshot.activeReact();
        JSONObject react = frame == null ? null : JSONObject.of("visitId", frame.visitId(), "agentName", frame.agentName(),
                "iterations", frame.iterations(), "messages", frame.messages().stream().map(CheckpointJson::encodeMessage).toList());
        return CheckpointJson.write(JSONObject.of("node", snapshot.node(), "visitId", snapshot.visitId(), "data", snapshot.data(),
                "activeReact", react, "pending", snapshot.pending(), "answer", snapshot.answer()));
    }

    private WorkflowBinding decode(ResultSet row, int index) throws SQLException {
        JSONObject value = CheckpointJson.readObject(row.getString("checkpoint"));
        JSONObject react = value.getJSONObject("activeReact");
        ReactFrame frame = react == null ? null : new ReactFrame(react.getString("visitId"), react.getString("agentName"),
                CheckpointJson.readMessages(react.getJSONArray("messages")), react.getIntValue("iterations"));
        // 图定义和版本从实例列读取，节点位置与当前访问从 JSON 快照恢复。
        WorkflowSnapshot snapshot = new WorkflowSnapshot(row.getString("definition"), row.getInt("definition_version"),
                value.getString("node"), value.getString("visitId"), value.getJSONObject("data"), frame,
                value.getObject("pending", PendingQuestion.class), value.getObject("answer", Answer.class));
        return new WorkflowBinding(row.getString("instance_id"), row.getLong("version"), snapshot);
    }
}
