package com.dataagent.persistence.service;

import com.alibaba.fastjson2.JSONObject;
import com.baomidou.mybatisplus.extension.toolkit.ChainWrappers;
import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AgentState;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.UserAnswer;
import com.dataagent.model.persistence.ConversationRunStatus;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.persistence.entity.WorkflowInstanceEntity;
import com.dataagent.persistence.mapper.WorkflowInstanceMapper;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.chat.messages.Message;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 保存一个工作流实例的唯一执行现场，执行权同时受账号、Run 和版本约束。 */
@Service
@RequiredArgsConstructor
public class WorkflowInstancePersistenceService {
    private static final String BUMP_VERSION = "version = version + 1";
    private static final String FOR_UPDATE = "FOR UPDATE";
    /** Run 失败或超轮次时需要收尾的工作流状态；WAITING 随 COMPLETED 原子提交，COMPLETED 实例不受影响。 */
    public static final List<String> INCOMPLETE_TARGET_STATUSES = List.of("RUNNING");

    private final WorkflowInstanceMapper mapper;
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
        mapper.insert(instance);
        bind(identity.userId(), sessionId, runId, initial.instanceId());
        return initial;
    }

    public WorkflowInstanceEntity findById(UUID userId, String instanceId) {
        return ChainWrappers.lambdaQueryChain(mapper)
                .eq(WorkflowInstanceEntity::getUserId, userId)
                .eq(WorkflowInstanceEntity::getWorkflowInstanceId, instanceId)
                .one();
    }

    // 受理事务用行锁领取等待实例，避免两个回复都拿到执行权。
    public Optional<WorkflowSnapshot> waiting(UUID userId, String sessionId) {
        return ChainWrappers.lambdaQueryChain(mapper)
                .eq(WorkflowInstanceEntity::getUserId, userId)
                .eq(WorkflowInstanceEntity::getSessionId, sessionId)
                .eq(WorkflowInstanceEntity::getWorkflowStatus, "WAITING")
                .last(FOR_UPDATE)
                .oneOpt()
                .map(this::decode);
    }

    // 只读查询场景（如会话详情快照）不加行锁，避免在 PostgreSQL readOnly 事务中触发 FOR UPDATE 异常。
    public Optional<WorkflowSnapshot> findWaiting(UUID userId, String sessionId) {
        return ChainWrappers.lambdaQueryChain(mapper)
                .eq(WorkflowInstanceEntity::getUserId, userId)
                .eq(WorkflowInstanceEntity::getSessionId, sessionId)
                .eq(WorkflowInstanceEntity::getWorkflowStatus, "WAITING")
                .oneOpt()
                .map(this::decode);
    }

    @Transactional
    public WorkflowSnapshot claim(UUID userId, String sessionId, String runId, WorkflowSnapshot waiting, UserAnswer answer) {
        WorkflowSnapshot claimed = waiting.withAnswer(answer);
        WorkflowInstanceEntity update = new WorkflowInstanceEntity();
        update.setOwnerRunId(runId);
        update.setWorkflowStatus("RUNNING");
        update.setWorkflowSnapshotJson(encodeSnapshot(claimed));
        boolean changed = ChainWrappers.lambdaUpdateChain(mapper)
                .eq(WorkflowInstanceEntity::getWorkflowInstanceId, waiting.instanceId())
                .eq(WorkflowInstanceEntity::getUserId, userId)
                .eq(WorkflowInstanceEntity::getSessionId, sessionId)
                .eq(WorkflowInstanceEntity::getInstanceVersion, waiting.instanceVersion())
                .eq(WorkflowInstanceEntity::getWorkflowStatus, "WAITING")
                .setSql(BUMP_VERSION)
                .update(update);
        requireOwnership(changed);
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

    private WorkflowSnapshot saveSnapshot(AccountIdentity identity, String runId, WorkflowSnapshot current, WorkflowSnapshot next, String status) {
        WorkflowInstanceEntity update = new WorkflowInstanceEntity();
        update.setWorkflowSnapshotJson(encodeSnapshot(next));
        update.setWorkflowStatus(status);
        boolean changed = ChainWrappers.lambdaUpdateChain(mapper)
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
        return next.withVersion(current.instanceVersion() + 1);
    }

    public void finishIncomplete(UUID userId, String runId, ConversationRunStatus runStatus) {
        String status = runStatus == ConversationRunStatus.ITERATION_LIMIT ? runStatus.name() : "FAILED";
        ChainWrappers.lambdaUpdateChain(mapper)
                .eq(WorkflowInstanceEntity::getUserId, userId)
                .eq(WorkflowInstanceEntity::getOwnerRunId, runId)
                .in(WorkflowInstanceEntity::getWorkflowStatus, INCOMPLETE_TARGET_STATUSES)
                .set(WorkflowInstanceEntity::getWorkflowStatus, status)
                .setSql(BUMP_VERSION)
                .update();
    }

    public void interruptActive() {
        ChainWrappers.lambdaUpdateChain(mapper)
                .eq(WorkflowInstanceEntity::getWorkflowStatus, "RUNNING")
                .set(WorkflowInstanceEntity::getWorkflowStatus, "INTERRUPTED")
                .setSql(BUMP_VERSION)
                .update();
    }

    private static void requireOwnership(boolean changed) {
        if (!changed) throw new IllegalStateException("工作流版本或执行权已经变化");
    }

    static String encodeSnapshot(WorkflowSnapshot snapshot) {
        AgentState node = snapshot.nodeState();
        JSONObject react = snapshot.activeAgentName() == null ? null : JSONObject.of(
                "agentName", snapshot.activeAgentName(),
                "iterations", node.getAgentIteration(),
                "messages", node.messages().stream().map(CheckpointJsonCodec::encodeMessage).toList(),
                "pendingBatch", CheckpointJsonCodec.encodePendingBatch(node.getPendingToolBatch()));
        JSONObject direct = snapshot.activeAgentName() == null && snapshot.directQuestion() != null
                ? CheckpointJsonCodec.encodeQuestion(snapshot.directQuestion()) : null;
        return CheckpointJsonCodec.write(JSONObject.of(
                "node", snapshot.nodeId(),
                "visitId", snapshot.nodeVisitId(),
                "data", snapshot.businessData(),
                "activeReact", react,
                "directQuestion", direct,
                "answer", snapshot.answer() == null ? null : CheckpointJsonCodec.encodeAnswer(snapshot.answer())));
    }

    private WorkflowSnapshot decode(WorkflowInstanceEntity row) {
        return decodeSnapshot(row.getWorkflowInstanceId(), row.getInstanceVersion(), row.getWorkflowName(),
                row.getDefinitionVersion(), row.getWorkflowSnapshotJson());
    }

    static WorkflowSnapshot decodeSnapshot(String instanceId, long instanceVersion, String workflowName,
            int definitionVersion, String workflowSnapshotJson) {
        JSONObject value = CheckpointJsonCodec.readObject(workflowSnapshotJson);
        JSONObject react = value.getJSONObject("activeReact");
        JSONObject directJson = value.getJSONObject("directQuestion");
        PendingQuestion direct = directJson == null ? null : CheckpointJsonCodec.decodeQuestion(directJson);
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
                state, react == null ? null : react.getString("agentName"),
                react == null ? direct : null,
                value.get("answer") == null ? null : CheckpointJsonCodec.decodeAnswer(value.getJSONObject("answer")));
    }
}
