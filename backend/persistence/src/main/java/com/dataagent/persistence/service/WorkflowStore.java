package com.dataagent.persistence.service;

import com.alibaba.fastjson2.JSONObject;
import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.persistence.ConversationRunStatus;
import com.dataagent.model.workflow.WorkflowBinding;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.model.workflow.WorkflowSnapshot.Answer;
import com.dataagent.model.workflow.WorkflowSnapshot.Pending;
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
        String instanceId = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO workflow_instance(instance_id,user_id,session_id,owner_run_id,definition,definition_version,status,checkpoint)
                VALUES (?,?,?,?,?,?,'RUNNING',CAST(? AS jsonb))
                """, instanceId, identity.userId(), sessionId, runId, initial.definition(), initial.definitionVersion(), encode(initial));
        bind(identity.userId(), sessionId, runId, instanceId);
        return new WorkflowBinding(instanceId, 0, initial);
    }

    public Optional<WorkflowBinding> waiting(UUID userId, String sessionId) {
        return jdbc.query("""
                SELECT * FROM workflow_instance WHERE user_id=? AND session_id=? AND status='WAITING'
                    AND NOT is_deleted FOR UPDATE
                """, this::decode, userId, sessionId).stream().findFirst();
    }

    public Optional<PendingQuestion> publicQuestion(UUID userId, String sessionId) {
        return jdbc.query("""
                SELECT checkpoint #> '{pending,question}' FROM workflow_instance
                WHERE user_id=? AND session_id=? AND status='WAITING' AND NOT is_deleted
                """, (row, index) -> CheckpointJson.readObject(row.getString(1)).to(PendingQuestion.class),
                userId, sessionId).stream().findFirst();
    }

    @Transactional
    public WorkflowBinding claim(UUID userId, String sessionId, String runId, WorkflowBinding waiting, Answer answer) {
        WorkflowSnapshot claimed = waiting.snapshot().withAnswer(answer);
        int changed = jdbc.update("""
                UPDATE workflow_instance SET owner_run_id=?, status='RUNNING', version=version+1, checkpoint=CAST(? AS jsonb)
                WHERE instance_id=? AND user_id=? AND session_id=? AND version=? AND status='WAITING' AND NOT is_deleted
                """, runId, encode(claimed), waiting.instanceId(), userId, sessionId, waiting.version());
        requireOwnership(changed);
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

    private WorkflowBinding save(AccountIdentity identity, String runId, WorkflowBinding current, WorkflowSnapshot next, String status) {
        int changed = jdbc.update("""
                UPDATE workflow_instance SET checkpoint=CAST(? AS jsonb), version=version+1, status=?
                WHERE user_id=? AND owner_run_id=? AND version=? AND instance_id=? AND definition=? AND definition_version=?
                    AND status='RUNNING' AND NOT is_deleted
                """, encode(next), status, identity.userId(), runId, current.version(), current.instanceId(),
                next.definition(), next.definitionVersion());
        requireOwnership(changed);
        return new WorkflowBinding(current.instanceId(), current.version() + 1, next);
    }

    public void finishIncomplete(UUID userId, String runId, ConversationRunStatus runStatus) {
        String status = runStatus == ConversationRunStatus.ITERATION_LIMIT ? runStatus.name() : "FAILED";
        jdbc.update("""
                UPDATE workflow_instance SET status=?, version=version+1
                WHERE user_id=? AND owner_run_id=? AND status='RUNNING' AND NOT is_deleted
                """, status, userId, runId);
    }

    public void interruptActive() {
        jdbc.update("UPDATE workflow_instance SET status='INTERRUPTED',version=version+1 WHERE status='RUNNING' AND NOT is_deleted");
    }

    private static void requireOwnership(int changed) {
        if (changed != 1) throw new IllegalStateException("工作流版本或执行权已经变化");
    }

    private static String encode(WorkflowSnapshot snapshot) {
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
        WorkflowSnapshot snapshot = new WorkflowSnapshot(row.getString("definition"), row.getInt("definition_version"),
                value.getString("node"), value.getString("visitId"), value.getJSONObject("data"), frame,
                value.getObject("pending", Pending.class), value.getObject("answer", Answer.class));
        return new WorkflowBinding(row.getString("instance_id"), row.getLong("version"), snapshot);
    }
}
