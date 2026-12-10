package com.dataagent.persistence.service;

import com.alibaba.fastjson2.JSONObject;
import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.persistence.ConversationRunStatus;
import com.dataagent.model.workflow.WorkflowBinding;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.model.workflow.WorkflowSnapshot.Answer;
import com.dataagent.model.workflow.WorkflowSnapshot.ReactFrame;
import com.dataagent.persistence.entity.WorkflowInstanceEntity;
import com.dataagent.persistence.mapper.WorkflowInstanceMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;
import java.util.UUID;

/** 保存一个实例的唯一执行现场，执行权同时受账号、Run 和版本约束。 */
@Service
@RequiredArgsConstructor
public class WorkflowStore extends ServiceImpl<WorkflowInstanceMapper, WorkflowInstanceEntity> {
    private static final String BUMP_VERSION = "version = version + 1";
    private static final String FOR_UPDATE = "FOR UPDATE";
    private final ChatRunService runs;

    @Transactional
    public WorkflowBinding start(AccountIdentity identity, String sessionId, String runId, WorkflowSnapshot initial) {
        // 启动生成独立工作流实例；工作流实例跨回复保持不变，拥有它的 Run 可以变化。
        String instanceId = UUID.randomUUID().toString();
        WorkflowInstanceEntity instance = new WorkflowInstanceEntity();
        instance.setInstanceId(instanceId);
        instance.setUserId(identity.userId());
        instance.setSessionId(sessionId);
        instance.setOwnerRunId(runId);
        instance.setDefinition(initial.workflowName());
        instance.setDefinitionVersion(initial.definitionVersion());
        instance.setStatus("RUNNING");
        instance.setCheckpoint(encode(initial));
        save(instance);
        bind(identity.userId(), sessionId, runId, instanceId);
        return new WorkflowBinding(instanceId, 0, initial);
    }

    // 受理事务用行锁领取等待实例，避免两个回复都拿到执行权。
    public Optional<WorkflowBinding> waiting(UUID userId, String sessionId) {
        return lambdaQuery()
                .eq(WorkflowInstanceEntity::getUserId, userId)
                .eq(WorkflowInstanceEntity::getSessionId, sessionId)
                .eq(WorkflowInstanceEntity::getStatus, "WAITING")
                .last(FOR_UPDATE)
                .oneOpt()
                .map(this::decode);
    }

    // 历史接口只投影 WAITING 实例的待答问题，不读取公开接口不需要的内部帧。
    public Optional<PendingQuestion> publicQuestion(UUID userId, String sessionId) {
        return lambdaQuery()
                .select(WorkflowInstanceEntity::getCheckpoint)
                .eq(WorkflowInstanceEntity::getUserId, userId)
                .eq(WorkflowInstanceEntity::getSessionId, sessionId)
                .eq(WorkflowInstanceEntity::getStatus, "WAITING")
                .oneOpt()
                .map(row -> CheckpointJson.readObject(row.getCheckpoint()).getObject("pending", PendingQuestion.class));
    }

    @Transactional
    public WorkflowBinding claim(UUID userId, String sessionId, String runId, WorkflowBinding waiting, Answer answer) {
        // 领取保留原节点和访问；在同一写入里记录答复并切换拥有它的 Run。
        WorkflowSnapshot claimed = waiting.snapshot().withAnswer(answer);
        WorkflowInstanceEntity update = new WorkflowInstanceEntity();
        update.setOwnerRunId(runId);
        update.setStatus("RUNNING");
        update.setCheckpoint(encode(claimed));
        boolean changed = lambdaUpdate()
                .eq(WorkflowInstanceEntity::getInstanceId, waiting.instanceId())
                .eq(WorkflowInstanceEntity::getUserId, userId)
                .eq(WorkflowInstanceEntity::getSessionId, sessionId)
                .eq(WorkflowInstanceEntity::getVersion, waiting.version())
                .eq(WorkflowInstanceEntity::getStatus, "WAITING")
                .setSql(BUMP_VERSION)
                .update(update);
        requireOwnership(changed);
        // 新聊天 Run 指向同一个实例，而不是从图的入口新建工作流。
        bind(userId, sessionId, runId, waiting.instanceId());
        return new WorkflowBinding(waiting.instanceId(), waiting.version() + 1, claimed);
    }

    private void bind(UUID userId, String sessionId, String runId, String instanceId) {
        requireOwnership(runs.bindWorkflowInstance(userId, sessionId, runId, instanceId));
    }

    public WorkflowBinding advance(AccountIdentity identity, String runId, WorkflowBinding current, WorkflowSnapshot next) {
        return saveSnapshot(identity, runId, current, next, "RUNNING");
    }

    public void finish(AccountIdentity identity, String runId, WorkflowBinding current, WorkflowSnapshot next) {
        saveSnapshot(identity, runId, current, next, next.pending() == null ? "COMPLETED" : "WAITING");
    }

    // 更新同时比对账号、拥有者、实例、定义和旧版本；过期运行不能覆盖新快照。
    private WorkflowBinding saveSnapshot(AccountIdentity identity, String runId, WorkflowBinding current, WorkflowSnapshot next, String status) {
        WorkflowInstanceEntity update = new WorkflowInstanceEntity();
        update.setCheckpoint(encode(next));
        update.setStatus(status);
        boolean changed = lambdaUpdate()
                .eq(WorkflowInstanceEntity::getUserId, identity.userId())
                .eq(WorkflowInstanceEntity::getOwnerRunId, runId)
                .eq(WorkflowInstanceEntity::getVersion, current.version())
                .eq(WorkflowInstanceEntity::getInstanceId, current.instanceId())
                .eq(WorkflowInstanceEntity::getDefinition, next.workflowName())
                .eq(WorkflowInstanceEntity::getDefinitionVersion, next.definitionVersion())
                .eq(WorkflowInstanceEntity::getStatus, "RUNNING")
                .setSql(BUMP_VERSION)
                .update(update);
        requireOwnership(changed);
        // 后续推进必须使用提交后返回的新版本。
        return new WorkflowBinding(current.instanceId(), current.version() + 1, next);
    }

    public void finishIncomplete(UUID userId, String runId, ConversationRunStatus runStatus) {
        String status = runStatus == ConversationRunStatus.ITERATION_LIMIT ? runStatus.name() : "FAILED";
        lambdaUpdate().eq(WorkflowInstanceEntity::getUserId, userId)
                .eq(WorkflowInstanceEntity::getOwnerRunId, runId)
                .eq(WorkflowInstanceEntity::getStatus, "RUNNING")
                .set(WorkflowInstanceEntity::getStatus, status)
                .setSql(BUMP_VERSION)
                .update();
    }

    // 冷启动只把原来运行中的实例标为中断，不重放外部操作；等待实例保留。
    public void interruptActive() {
        lambdaUpdate().eq(WorkflowInstanceEntity::getStatus, "RUNNING")
                .set(WorkflowInstanceEntity::getStatus, "INTERRUPTED")
                .setSql(BUMP_VERSION)
                .update();
    }

    private static void requireOwnership(boolean changed) {
        if (!changed) throw new IllegalStateException("工作流版本或执行权已经变化");
    }

    private static String encode(WorkflowSnapshot snapshot) {
        // 业务数据、节点帧和待答信息一起保存，不把临时工具上下文写进去。
        ReactFrame frame = snapshot.activeReact();
        JSONObject react = frame == null ? null : JSONObject.of("visitId", frame.visitId(), "agentName", frame.agentName(),
                "iterations", frame.iterations(), "messages", frame.messages().stream().map(CheckpointJson::encodeMessage).toList());
        return CheckpointJson.write(JSONObject.of("node", snapshot.node(), "visitId", snapshot.visitId(), "data", snapshot.data(),
                "activeReact", react, "pending", snapshot.pending(), "answer", snapshot.answer()));
    }

    private WorkflowBinding decode(WorkflowInstanceEntity row) {
        JSONObject value = CheckpointJson.readObject(row.getCheckpoint());
        JSONObject react = value.getJSONObject("activeReact");
        ReactFrame frame = react == null ? null : new ReactFrame(react.getString("visitId"), react.getString("agentName"),
                CheckpointJson.readMessages(react.getJSONArray("messages")), react.getIntValue("iterations"));
        // 图定义和版本从实例列读取，节点位置与当前访问从 JSON 快照恢复。
        WorkflowSnapshot snapshot = new WorkflowSnapshot(row.getDefinition(), row.getDefinitionVersion(),
                value.getString("node"), value.getString("visitId"), value.getJSONObject("data"), frame,
                value.getObject("pending", PendingQuestion.class), value.getObject("answer", Answer.class));
        return new WorkflowBinding(row.getInstanceId(), row.getVersion(), snapshot);
    }
}
