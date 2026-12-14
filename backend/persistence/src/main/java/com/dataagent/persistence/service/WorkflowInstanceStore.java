package com.dataagent.persistence.service;

import com.alibaba.fastjson2.JSONObject;
import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AgentState;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.persistence.ConversationRunStatus;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.model.chat.UserAnswer;
import com.dataagent.persistence.entity.WorkflowInstanceEntity;
import com.dataagent.persistence.mapper.WorkflowInstanceMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.chat.messages.Message;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** 保存一个实例的唯一执行现场，执行权同时受账号、Run 和版本约束。 */
@Service
@RequiredArgsConstructor
public class WorkflowInstanceStore extends ServiceImpl<WorkflowInstanceMapper, WorkflowInstanceEntity> {
    private static final String BUMP_VERSION = "version = version + 1";
    private static final String FOR_UPDATE = "FOR UPDATE";
    /** Run 失败或超轮次时需要收尾的工作流状态；已 COMPLETED 的实例不受影响。 */
    public static final List<String> INCOMPLETE_TARGET_STATUSES = List.of("RUNNING", "WAITING");
    private final ChatRunPersistenceService chatRunPersistenceService;

    @Transactional
    public WorkflowSnapshot start(AccountIdentity identity, String sessionId, String runId, WorkflowSnapshot initial) {
        WorkflowInstanceEntity instance = new WorkflowInstanceEntity();
        instance.setWorkflowInstanceId(initial.instanceId());
        instance.setUserId(identity.userId());
        instance.setSessionId(sessionId);
        instance.setOwnerRunId(runId);
        instance.setWorkflowName(initial.workflowName());
        instance.setDefinitionVersion(initial.definitionVersion());
        instance.setWorkflowStatus("RUNNING");
        instance.setWorkflowSnapshotJson(encodeSnapshot(initial));
        save(instance);
        bind(identity.userId(), sessionId, runId, initial.instanceId());
        return initial;
    }

    // 受理事务用行锁领取等待实例，避免两个回复都拿到执行权。
    public Optional<WorkflowSnapshot> waiting(UUID userId, String sessionId) {
        return lambdaQuery()
                .eq(WorkflowInstanceEntity::getUserId, userId)
                .eq(WorkflowInstanceEntity::getSessionId, sessionId)
                .eq(WorkflowInstanceEntity::getWorkflowStatus, "WAITING")
                .last(FOR_UPDATE)
                .oneOpt()
                .map(this::decode);
    }

    // 只读查询场景（如会话详情快照）不加行锁，避免在 PostgreSQL readOnly 事务中触发 FOR UPDATE 异常。
    public Optional<WorkflowSnapshot> findWaiting(UUID userId, String sessionId) {
        return lambdaQuery()
                .eq(WorkflowInstanceEntity::getUserId, userId)
                .eq(WorkflowInstanceEntity::getSessionId, sessionId)
                .eq(WorkflowInstanceEntity::getWorkflowStatus, "WAITING")
                .oneOpt()
                .map(this::decode);
    }

    @Transactional
    public WorkflowSnapshot claim(UUID userId, String sessionId, String runId, WorkflowSnapshot waiting, UserAnswer answer) {
        // 领取保留原节点和访问；在同一写入里记录答复并切换拥有它的 Run。
        WorkflowSnapshot claimed = waiting.withAnswer(answer);
        WorkflowInstanceEntity update = new WorkflowInstanceEntity();
        update.setOwnerRunId(runId);
        update.setWorkflowStatus("RUNNING");
        update.setWorkflowSnapshotJson(encodeSnapshot(claimed));
        boolean changed = lambdaUpdate()
                .eq(WorkflowInstanceEntity::getWorkflowInstanceId, waiting.instanceId())
                .eq(WorkflowInstanceEntity::getUserId, userId)
                .eq(WorkflowInstanceEntity::getSessionId, sessionId)
                .eq(WorkflowInstanceEntity::getInstanceVersion, waiting.instanceVersion())
                .eq(WorkflowInstanceEntity::getWorkflowStatus, "WAITING")
                .setSql(BUMP_VERSION)
                .update(update);
        requireOwnership(changed);
        // 新聊天 Run 指向同一个实例，而不是从图的入口新建工作流。
        bind(userId, sessionId, runId, waiting.instanceId());
        return claimed.withVersion(waiting.instanceVersion() + 1);
    }

    private void bind(UUID userId, String sessionId, String runId, String instanceId) {
        requireOwnership(chatRunPersistenceService.bindWorkflowInstance(userId, sessionId, runId, instanceId));
    }

    public WorkflowSnapshot advance(AccountIdentity identity, String runId, WorkflowSnapshot current, WorkflowSnapshot next) {
        return saveSnapshot(identity, runId, current, next, "RUNNING");
    }

    public void finish(AccountIdentity identity, String runId, WorkflowSnapshot current, WorkflowSnapshot next) {
        saveSnapshot(identity, runId, current, next, next.pendingQuestion() == null ? "COMPLETED" : "WAITING");
    }

    // 更新同时比对账号、拥有者、实例、定义和旧版本；过期运行不能覆盖新快照。
    private WorkflowSnapshot saveSnapshot(AccountIdentity identity, String runId, WorkflowSnapshot current, WorkflowSnapshot next, String status) {
        WorkflowInstanceEntity update = new WorkflowInstanceEntity();
        update.setWorkflowSnapshotJson(encodeSnapshot(next));
        update.setWorkflowStatus(status);
        boolean changed = lambdaUpdate()
                .eq(WorkflowInstanceEntity::getUserId, identity.userId())
                .eq(WorkflowInstanceEntity::getOwnerRunId, runId)
                .eq(WorkflowInstanceEntity::getInstanceVersion, current.instanceVersion())
                .eq(WorkflowInstanceEntity::getWorkflowInstanceId, current.instanceId())
                .eq(WorkflowInstanceEntity::getWorkflowName, next.workflowName())
                .eq(WorkflowInstanceEntity::getDefinitionVersion, next.definitionVersion())
                .eq(WorkflowInstanceEntity::getWorkflowStatus, "RUNNING")
                .setSql(BUMP_VERSION)
                .update(update);
        requireOwnership(changed);
        // 后续推进必须使用提交后返回的新版本。
        return next.withVersion(current.instanceVersion() + 1);
    }

    public void finishIncomplete(UUID userId, String runId, ConversationRunStatus runStatus) {
        String status = runStatus == ConversationRunStatus.ITERATION_LIMIT ? runStatus.name() : "FAILED";
        lambdaUpdate().eq(WorkflowInstanceEntity::getUserId, userId)
                .eq(WorkflowInstanceEntity::getOwnerRunId, runId)
                .in(WorkflowInstanceEntity::getWorkflowStatus, INCOMPLETE_TARGET_STATUSES)
                .set(WorkflowInstanceEntity::getWorkflowStatus, status)
                .setSql(BUMP_VERSION)
                .update();
    }

    public List<WorkflowInstanceEntity> waitingWithAbnormalOwner() {
        return lambdaQuery().eq(WorkflowInstanceEntity::getWorkflowStatus, "WAITING")
                .exists("""
                        SELECT 1 FROM chat_run r WHERE r.run_id = workflow_instance.owner_run_id
                        AND r.user_id = workflow_instance.user_id AND r.session_id = workflow_instance.session_id
                        AND r.status NOT IN ('RUNNING', 'COMPLETED') AND NOT r.is_deleted
                        """).list();
    }

    public void interruptWaiting(UUID userId, String instanceId, long version) {
        lambdaUpdate().eq(WorkflowInstanceEntity::getUserId, userId)
                .eq(WorkflowInstanceEntity::getWorkflowInstanceId, instanceId)
                .eq(WorkflowInstanceEntity::getInstanceVersion, version)
                .eq(WorkflowInstanceEntity::getWorkflowStatus, "WAITING")
                .set(WorkflowInstanceEntity::getWorkflowStatus, "INTERRUPTED").setSql(BUMP_VERSION).update();
    }

    // 冷启动只把原来运行中的实例标为中断，不重放外部操作；等待实例保留。
    public void interruptActive() {
        lambdaUpdate().eq(WorkflowInstanceEntity::getWorkflowStatus, "RUNNING")
                .set(WorkflowInstanceEntity::getWorkflowStatus, "INTERRUPTED")
                .setSql(BUMP_VERSION)
                .update();
    }

    private static void requireOwnership(boolean changed) {
        if (!changed) throw new IllegalStateException("工作流版本或执行权已经变化");
    }

    static String encodeSnapshot(WorkflowSnapshot snapshot) {
        // 业务数据、节点帧和待答信息一起保存，不把临时工具上下文写进去。
        AgentState node = snapshot.nodeState();
        JSONObject react = snapshot.activeAgentName() == null ? null : JSONObject.of(
                "visitId", snapshot.activeVisitId(), "agentName", snapshot.activeAgentName(),
                "iterations", node.getAgentIteration(), "messages", node.messages().stream().map(CheckpointJsonCodec::encodeMessage).toList(),
                "pendingBatch", CheckpointJsonCodec.encodePendingBatch(node.getPendingToolBatch()));
        return CheckpointJsonCodec.write(JSONObject.of("node", snapshot.nodeId(), "visitId", snapshot.nodeVisitId(), "data", snapshot.businessData(),
                "activeReact", react, "pending", snapshot.pendingQuestion() == null ? null : CheckpointJsonCodec.encodeQuestion(snapshot.pendingQuestion()),
                "answer", snapshot.answer() == null ? null : CheckpointJsonCodec.encodeAnswer(snapshot.answer())));
    }

    private WorkflowSnapshot decode(WorkflowInstanceEntity row) {
        // 图定义和版本从实例列读取，节点位置与当前访问从 JSON 快照恢复。
        return decodeSnapshot(row.getWorkflowInstanceId(), row.getInstanceVersion(), row.getWorkflowName(),
                row.getDefinitionVersion(), row.getWorkflowSnapshotJson());
    }

    static WorkflowSnapshot decodeSnapshot(String instanceId, long instanceVersion, String workflowName,
            int definitionVersion, String workflowSnapshotJson) {
        JSONObject value = CheckpointJsonCodec.readObject(workflowSnapshotJson);
        JSONObject react = value.getJSONObject("activeReact");
        PendingQuestion pending = value.get("pending") == null ? null : CheckpointJsonCodec.decodeQuestion(value.getJSONObject("pending"));
        List<Message> messages = react == null ? List.of() : CheckpointJsonCodec.readMessages(react.getJSONArray("messages"));
        AgentState state = new AgentState(messages, value.getJSONObject("data"));
        if (react != null) {
            state.setAgentIteration(react.getIntValue("iterations"));
            JSONObject storedBatch = react.getJSONObject("pendingBatch");
            if (storedBatch != null) {
                CheckpointJsonCodec.restorePendingBatch(state, storedBatch);
            }
        }
        return new WorkflowSnapshot(instanceId, instanceVersion, workflowName, definitionVersion,
                value.getString("node"), value.getString("visitId"),
                state, react == null ? null : react.getString("agentName"), react == null ? null : react.getString("visitId"),
                react == null ? pending : null, value.get("answer") == null ? null : CheckpointJsonCodec.decodeAnswer(value.getJSONObject("answer")));
    }
}
