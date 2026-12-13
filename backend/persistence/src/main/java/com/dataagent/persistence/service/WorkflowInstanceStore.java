package com.dataagent.persistence.service;

import com.dataagent.model.persistence.RestoredToolBatch;
import com.alibaba.fastjson2.JSONObject;
import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.PendingToolBatch;
import com.dataagent.model.persistence.ConversationRunStatus;
import com.dataagent.model.workflow.WorkflowBinding;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.model.chat.UserAnswer;
import com.dataagent.model.workflow.WorkflowReactState;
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
    private final ChatRunPersistenceService chatRunPersistenceService;

    @Transactional
    public WorkflowBinding start(AccountIdentity identity, String sessionId, String runId, WorkflowSnapshot initial) {
        // 启动生成独立工作流实例；工作流实例跨回复保持不变，拥有它的 Run 可以变化。
        String instanceId = UUID.randomUUID().toString();
        WorkflowInstanceEntity instance = new WorkflowInstanceEntity();
        instance.setWorkflowInstanceId(instanceId);
        instance.setUserId(identity.userId());
        instance.setSessionId(sessionId);
        instance.setOwnerRunId(runId);
        instance.setWorkflowName(initial.workflowName());
        instance.setDefinitionVersion(initial.definitionVersion());
        instance.setWorkflowStatus("RUNNING");
        instance.setWorkflowSnapshotJson(encodeSnapshot(initial));
        save(instance);
        bind(identity.userId(), sessionId, runId, instanceId);
        return new WorkflowBinding(instanceId, 0, initial);
    }

    // 受理事务用行锁领取等待实例，避免两个回复都拿到执行权。
    public Optional<WorkflowBinding> waiting(UUID userId, String sessionId) {
        return lambdaQuery()
                .eq(WorkflowInstanceEntity::getUserId, userId)
                .eq(WorkflowInstanceEntity::getSessionId, sessionId)
                .eq(WorkflowInstanceEntity::getWorkflowStatus, "WAITING")
                .last(FOR_UPDATE)
                .oneOpt()
                .map(this::decode);
    }

    // 历史接口只投影 WAITING 实例的待答问题，不读取公开接口不需要的内部帧。
    public Optional<PendingQuestion> publicQuestion(UUID userId, String sessionId) {
        return lambdaQuery()
                .select(WorkflowInstanceEntity::getWorkflowSnapshotJson)
                .eq(WorkflowInstanceEntity::getUserId, userId)
                .eq(WorkflowInstanceEntity::getSessionId, sessionId)
                .eq(WorkflowInstanceEntity::getWorkflowStatus, "WAITING")
                .oneOpt()
                .map(row -> CheckpointJsonCodec.readObject(row.getWorkflowSnapshotJson()).getJSONObject("pending"))
                .map(CheckpointJsonCodec::decodeQuestion);
    }

    @Transactional
    public WorkflowBinding claim(UUID userId, String sessionId, String runId, WorkflowBinding waiting, UserAnswer answer) {
        // 领取保留原节点和访问；在同一写入里记录答复并切换拥有它的 Run。
        WorkflowSnapshot claimed = waiting.snapshot().withAnswer(answer);
        WorkflowInstanceEntity update = new WorkflowInstanceEntity();
        update.setOwnerRunId(runId);
        update.setWorkflowStatus("RUNNING");
        update.setWorkflowSnapshotJson(encodeSnapshot(claimed));
        boolean changed = lambdaUpdate()
                .eq(WorkflowInstanceEntity::getWorkflowInstanceId, waiting.workflowInstanceId())
                .eq(WorkflowInstanceEntity::getUserId, userId)
                .eq(WorkflowInstanceEntity::getSessionId, sessionId)
                .eq(WorkflowInstanceEntity::getInstanceVersion, waiting.instanceVersion())
                .eq(WorkflowInstanceEntity::getWorkflowStatus, "WAITING")
                .setSql(BUMP_VERSION)
                .update(update);
        requireOwnership(changed);
        // 新聊天 Run 指向同一个实例，而不是从图的入口新建工作流。
        bind(userId, sessionId, runId, waiting.workflowInstanceId());
        return new WorkflowBinding(waiting.workflowInstanceId(), waiting.instanceVersion() + 1, claimed);
    }

    private void bind(UUID userId, String sessionId, String runId, String instanceId) {
        requireOwnership(chatRunPersistenceService.bindWorkflowInstance(userId, sessionId, runId, instanceId));
    }

    public WorkflowBinding advance(AccountIdentity identity, String runId, WorkflowBinding current, WorkflowSnapshot next) {
        return saveSnapshot(identity, runId, current, next, "RUNNING");
    }

    public void finish(AccountIdentity identity, String runId, WorkflowBinding current, WorkflowSnapshot next) {
        saveSnapshot(identity, runId, current, next, next.pendingQuestion() == null ? "COMPLETED" : "WAITING");
    }

    // 更新同时比对账号、拥有者、实例、定义和旧版本；过期运行不能覆盖新快照。
    private WorkflowBinding saveSnapshot(AccountIdentity identity, String runId, WorkflowBinding current, WorkflowSnapshot next, String status) {
        WorkflowInstanceEntity update = new WorkflowInstanceEntity();
        update.setWorkflowSnapshotJson(encodeSnapshot(next));
        update.setWorkflowStatus(status);
        boolean changed = lambdaUpdate()
                .eq(WorkflowInstanceEntity::getUserId, identity.userId())
                .eq(WorkflowInstanceEntity::getOwnerRunId, runId)
                .eq(WorkflowInstanceEntity::getInstanceVersion, current.instanceVersion())
                .eq(WorkflowInstanceEntity::getWorkflowInstanceId, current.workflowInstanceId())
                .eq(WorkflowInstanceEntity::getWorkflowName, next.workflowName())
                .eq(WorkflowInstanceEntity::getDefinitionVersion, next.definitionVersion())
                .eq(WorkflowInstanceEntity::getWorkflowStatus, "RUNNING")
                .setSql(BUMP_VERSION)
                .update(update);
        requireOwnership(changed);
        // 后续推进必须使用提交后返回的新版本。
        return new WorkflowBinding(current.workflowInstanceId(), current.instanceVersion() + 1, next);
    }

    public void finishIncomplete(UUID userId, String runId, ConversationRunStatus runStatus) {
        String status = runStatus == ConversationRunStatus.ITERATION_LIMIT ? runStatus.name() : "FAILED";
        lambdaUpdate().eq(WorkflowInstanceEntity::getUserId, userId)
                .eq(WorkflowInstanceEntity::getOwnerRunId, runId)
                .eq(WorkflowInstanceEntity::getWorkflowStatus, "RUNNING")
                .set(WorkflowInstanceEntity::getWorkflowStatus, status)
                .setSql(BUMP_VERSION)
                .update();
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
        WorkflowReactState frame = snapshot.activeReactState();
        JSONObject react = frame == null ? null : JSONObject.of("visitId", frame.nodeVisitId(), "agentName", frame.agentName(),
                "iterations", frame.modelIterationCount(), "messages", frame.messages().stream().map(CheckpointJsonCodec::encodeMessage).toList(),
                "pendingBatch", frame.pendingToolBatch() == null ? null : CheckpointJsonCodec.encodePendingBatch(frame.pendingToolBatch()));
        return CheckpointJsonCodec.write(JSONObject.of("node", snapshot.nodeId(), "visitId", snapshot.nodeVisitId(), "data", snapshot.businessData(),
                "activeReact", react, "pending", snapshot.pendingQuestion() == null ? null : CheckpointJsonCodec.encodeQuestion(snapshot.pendingQuestion()),
                "answer", snapshot.answer() == null ? null : CheckpointJsonCodec.encodeAnswer(snapshot.answer())));
    }

    private WorkflowBinding decode(WorkflowInstanceEntity row) {
        // 图定义和版本从实例列读取，节点位置与当前访问从 JSON 快照恢复。
        WorkflowSnapshot snapshot = decodeSnapshot(row.getWorkflowName(), row.getDefinitionVersion(), row.getWorkflowSnapshotJson());
        return new WorkflowBinding(row.getWorkflowInstanceId(), row.getInstanceVersion(), snapshot);
    }

    static WorkflowSnapshot decodeSnapshot(String workflowName, int definitionVersion, String workflowSnapshotJson) {
        JSONObject value = CheckpointJsonCodec.readObject(workflowSnapshotJson);
        PendingQuestion pending = value.get("pending") == null ? null : CheckpointJsonCodec.decodeQuestion(value.getJSONObject("pending"));
        return new WorkflowSnapshot(workflowName, definitionVersion, value.getString("node"), value.getString("visitId"),
                value.getJSONObject("data"), decodeFrame(value.getJSONObject("activeReact"), pending), pending,
                value.get("answer") == null ? null : CheckpointJsonCodec.decodeAnswer(value.getJSONObject("answer")));
    }

    private static WorkflowReactState decodeFrame(JSONObject react, PendingQuestion pending) {
        if (react == null) return null;
        List<Message> messages = CheckpointJsonCodec.readMessages(react.getJSONArray("messages"));
        PendingToolBatch batch = null;
        JSONObject storedBatch = react.getJSONObject("pendingBatch");
        if (storedBatch != null) {
            RestoredToolBatch restored = CheckpointJsonCodec.decodePendingBatch(storedBatch, messages);
            messages = restored.messages();
            batch = restored.batch();
        } else if (pending != null) {
            // 旧快照把节点内断点写在末尾批次的 metadata 里。
            RestoredToolBatch restored = CheckpointJsonCodec.restoreLegacyPending(pending, messages);
            messages = restored.messages();
            batch = restored.batch();
        }
        return new WorkflowReactState(react.getString("visitId"), react.getString("agentName"), messages,
                react.getIntValue("iterations"), batch);
    }
}
