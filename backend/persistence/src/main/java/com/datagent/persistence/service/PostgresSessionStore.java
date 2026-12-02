package com.datagent.persistence.service;

import com.datagent.persistence.mapper.ModelingSessionMapper;
import com.datagent.persistence.mapper.GitEditMapper;
import com.datagent.persistence.RunLeaseService;
import com.datagent.persistence.entity.ContextCheckpointEntity;
import com.datagent.persistence.entity.MessageEntity;
import com.datagent.persistence.entity.RunEntity;
import com.datagent.persistence.entity.SessionEntity;
import com.datagent.persistence.convetors.SessionMapping;
import com.datagent.persistence.mapper.RunMapper;

import com.datagent.exception.SessionException;
import com.datagent.persistence.SessionStore;

import com.datagent.persistence.SessionMessage;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

/** 管理一轮对话的事务、消息及读取视图。 */
@Service
@RequiredArgsConstructor
public class PostgresSessionStore implements SessionStore {
    private static final String LOCK_RUN = "FOR UPDATE";
    // 第二版资产上下文只含仓库相对路径与文件原文；第一版摘要可能混有 Git 来源。
    private static final int CHECKPOINT_FORMAT = 2;
    /** 展示原工具调用的持久远端结果，包括已结束运行的迟到核对。 */
    private final GitEditMapper edits;
    /** 建模会话绑定独立于环境及部署。 */
    private final ModelingSessionMapper modelingSessions;
    /** 多副本模式下校验执行归属，单副本模式沿用既有恢复。 */
    private final RunLeaseService leases;
    /** 会话与活动运行指针。 */
    private final SessionPersistence sessions;
    /** 会话中的独立运行记录。 */
    private final RunPersistence runs;
    /** 保存完整的角色消息。 */
    private final MessagePersistence messages;
    /** 模型摘要检查点，不参与聊天显示查询。 */
    private final ContextCheckpointPersistence checkpoints;
    /** 消息 JSON 编解码器。 */
    private final ObjectMapper json;

    /** 由 MapStruct 生成的会话模型与持久化实体映射。 */
    private final SessionMapping mapping;

    @Override
    public List<RecentSession> recent(String agentKey) {
        // 只加载侧栏摘要，消息正文仍通过单会话快照读取。
        return sessions.getBaseMapper().recent(agentKey);
    }

    @Override
    public String createSession(String agentKey, UUID environmentId, String loginName) {
        // 将平台校验过的环境标识写入，会话后续只读此绑定。
        SessionEntity session = new SessionEntity();
        session.setId(UUID.randomUUID().toString());
        session.setAgentKey(agentKey);
        session.setAccountId(OWNER);
        session.setLoginName(loginName);
        session.setMode(QA);
        session.setEnvironmentId(environmentId);
        sessions.save(session);
        return session.getId();
    }

    @Transactional
    @Override
    public String beginRun(String sessionId, String userText) {
        GraphRun invocation = openTurn(sessionId, SessionMessage.user(userText));
        recordInput(invocation);
        return invocation.runId();
    }

    @Override
    @Transactional
    public GraphRun openTurn(String sessionId, SessionMessage user) {
        // 条件更新在数据库内占用会话行，竞争失败时不会写入轮次或消息。
        String id = UUID.randomUUID().toString();
        boolean acquired = sessions.lambdaUpdate().eq(SessionEntity::getAccountId, OWNER).eq(SessionEntity::getId, sessionId)
                .and(q -> q.isNotNull(SessionEntity::getEnvironmentId).or().eq(SessionEntity::getBranchReady, true))
                .isNull(SessionEntity::getActiveRunId).set(SessionEntity::getActiveRunId, id).update();
        if (!acquired) {
            // 迁移前的会话仅能读取历史，单独提示用户新建并选择环境。
            SessionEntity current = requireSession(sessionId);
            if (current.getEnvironmentId() == null && !Boolean.TRUE.equals(current.getBranchReady())) {
                throw new SessionException(SessionException.Reason.UNBOUND_ENVIRONMENT, "此历史会话未绑定环境，请新建会话");
            }
            throw new SessionException(SessionException.Reason.ACTIVE_RUN, "该会话已有运行中的请求");
        }
        RunEntity run = new RunEntity();
        run.setId(id);
        run.setSessionId(sessionId);
        run.setTurnNo(runs.getBaseMapper().nextTurn(sessionId));
        run.setStatus(RUNNING);
        runs.save(run);
        leases.claim(id);
        runs.getBaseMapper().initUsage(id);
        return graphRun(run, user);
    }

    @Override
    @Transactional
    public void recordInput(GraphRun invocation) {
        // 图已接收输入时生成界面回放。相同节点重复通知不能重复插入用户消息。
        requireRunningRun(invocation.runId());
        SessionMessage saved = messageAt(invocation.runId(), 0);
        if (saved == null) appendLocked(invocation.runId(), invocation.user());
        else if (!saved.equals(invocation.user())) throw new IllegalStateException("运行输入不一致");
    }

    /** 业务与摘要独立计数；即使模型抛错或服务停止，已发起次数仍可查询。 */
    @Override
    public void countModelCall(String runId, boolean summary) {
        RunMapper mapper = runs.getBaseMapper();
        if (summary) mapper.countSummary(runId);
        else mapper.countBusiness(runId);
    }

    /** 一次交换结束后只累计端点实际给出的维度。 */
    @Override
    public void addTokens(String runId, Long input, Long output) {
        if (input != null || output != null) runs.getBaseMapper().addTokens(runId, input, output);
    }

    @Transactional
    @Override
    public int append(String id, SessionMessage message) {
        if (leases.enabled()) requireRunningRun(id);
        return appendLocked(id, message);
    }

    private int appendLocked(String id, SessionMessage message) {
        // 同一 Run 只有一个写入者，唯一约束保护消息顺序。
        MessageEntity row = new MessageEntity();
        row.setRunId(id);
        row.setSeq(messages.getBaseMapper().nextSequence(id));
        row.setPayload(json.writeValueAsString(message));
        if (!messages.save(row)) throw new IllegalStateException("消息未保存");
        return row.getSeq();
    }

    @Override
    @Transactional(readOnly = true)
    public GraphRun graphRun(String runId) {
        // 同一运行的状态绑定只能从服务端会话读取。
        return graphRun(runs.getById(runId), messageAt(runId, 0));
    }

    private GraphRun graphRun(RunEntity run, SessionMessage user) {
        SessionEntity session = requireSession(run.getSessionId());
        return new GraphRun(run.getId(), session.getId(), session.getAccountId(), session.getLoginName(), session.getAgentKey(),
                session.getMode(), session.getEnvironmentId(), modelingSessions.binding(session.getId()),
                session.getGraphCheckpointId(), run.getTurnNo(), user);
    }

    @Override
    @Transactional
    public int commitGraphReply(String runId, SessionMessage reply, Checkpoint checkpoint, UUID assetBuildId, String checkpointId) {
        // 锁定仍归当前实例的运行，将最终消息和成功状态一同提交。
        requireRunningRun(runId);
        int seq = appendLocked(runId, reply);
        // 图数据已经写入，只有持有会话的本轮可以发布新的检查点引用。
        if (checkpointId != null && !sessions.lambdaUpdate().eq(SessionEntity::getActiveRunId, runId)
                .set(SessionEntity::getGraphCheckpointId, checkpointId).update()) {
            throw new IllegalStateException("运行已失去会话归属");
        }
        complete(runId, checkpoint, assetBuildId);
        return seq;
    }

    private RunEntity lockRun(String runId) {
        return runs.lambdaQuery().eq(RunEntity::getId, runId).last(LOCK_RUN).one();
    }

    private RunEntity requireRunningRun(String runId) {
        RunEntity run = lockRun(runId);
        if (run == null || !RUNNING.equals(run.getStatus()) || !leases.active(runId)) throw new IllegalStateException("运行已结束");
        return run;
    }

    @Override
    public String memoryOwner(String runId) {
        RunEntity run = runs.getById(runId);
        if (run == null) throw new IllegalStateException("运行不存在");
        return requireSession(run.getSessionId()).getAgentKey();
    }

    /** 锁定工具所属运行，必须在工具执行事务中调用。 */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    @Override
    public ToolRunGuard lockToolRun(String runId) {
        RunEntity run = lockRun(runId);
        if (run == null) throw new IllegalStateException("运行不存在");
        // 工具上下文从已锁运行的持久化会话推导环境。
        SessionEntity session = requireSession(run.getSessionId());
        return new ToolRunGuard(run.getSessionId(), session.getAgentKey(), session.getEnvironmentId(), RUNNING.equals(run.getStatus()) && leases.active(runId));
    }

    /** 从助手的真实调用序号定位回执；不得将另一次模型请求的同名 ID 当成重放。 */
    @Override
    public SessionMessage recordedToolResult(String runId, int assistantSeq, SessionMessage.ToolCall call) {
        SessionMessage assistant = messageAt(runId, assistantSeq);
        if (assistant == null || !SessionMessage.ASSISTANT.equals(assistant.role())) {
            throw new IllegalStateException("找不到工具调用的助手消息");
        }
        int index = assistant.calls().indexOf(call);
        if (index < 0) throw new IllegalStateException("工具调用与落库原文不符");
        SessionMessage result = messageAt(runId, assistantSeq + index + 1);
        if (result == null) return null;
        if (!SessionMessage.TOOL.equals(result.role()) || !call.id().equals(result.toolCallId())) {
            throw new IllegalStateException("工具结果与调用顺序不符");
        }
        return result;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    @Override
    public ContextInput context(String id) {
        return context(id, true);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    @Override
    public ContextInput context(String id, boolean useCheckpoint) {
        // 从同一数据库快照读取检查点和成功轮次，不再按固定轮数丢历史。
        RunEntity current = runs.getById(id);
        ContextCheckpointEntity saved = useCheckpoint ? checkpoints.getById(current.getSessionId()) : null;
        SessionStore.Checkpoint checkpoint = saved != null && (saved.getFormatVersion() == CHECKPOINT_FORMAT
                || saved.getFormatVersion() == 1 && saved.getAssetBuildId() == null)
                ? mapping.toCheckpoint(saved) : null;
        List<RunEntity> previous = runs.lambdaQuery().eq(RunEntity::getSessionId, current.getSessionId())
                .gt(RunEntity::getTurnNo, checkpoint == null ? 0 : checkpoint.throughTurn())
                .lt(RunEntity::getTurnNo, current.getTurnNo()).eq(RunEntity::getStatus, SUCCEEDED)
                .orderByAsc(RunEntity::getTurnNo).list();
        Map<String, List<SessionMessage>> grouped = readMessages(previous);
        // 旧工具的回执和衍生回答包含分支、提交号；只向模型回放原用户问题。页面快照继续显示原文。
        Map<Integer, UUID> assetBuilds = new HashMap<>();
        for (RunEntity run : previous) {
            if (run.getAssetBuildId() == null) continue;
            if (Objects.equals(run.getAssetContextFormat(), CHECKPOINT_FORMAT)) {
                assetBuilds.put(run.getTurnNo(), run.getAssetBuildId());
            } else {
                grouped.computeIfPresent(run.getId(), (key, rows) -> rows.stream()
                        .filter(message -> SessionMessage.USER.equals(message.role())).toList());
            }
        }
        List<SessionStore.RunView> history = previous.stream().map(run -> mapping.toView(run, grouped.getOrDefault(run.getId(), List.of()))).toList();
        return new ContextInput(current.getTurnNo(), messageAt(id, 0), checkpoint, history,
                requireSession(current.getSessionId()).getEnvironmentId(), assetBuilds);
    }

    private SessionMessage messageAt(String runId, int seq) {
        MessageEntity row = messages.lambdaQuery().eq(MessageEntity::getRunId, runId)
                .eq(MessageEntity::getSeq, seq).one();
        return row == null ? null : json.readValue(row.getPayload(), SessionMessage.class);
    }

    @Transactional
    @Override
    public void finish(String id, SessionMessage answer) {
        finishWithContext(id, answer, null);
    }

    @Transactional
    @Override
    public void finishWithContext(String id, SessionMessage answer, Checkpoint checkpoint) {
        RunEntity run = lockRun(id);
        if (run == null || !RUNNING.equals(run.getStatus())) return;
        append(id, answer);
        complete(id, checkpoint, null);
    }

    private void complete(String id, Checkpoint checkpoint, UUID assetBuildId) {
        if (!close(id, SUCCEEDED, null, assetBuildId)) throw new IllegalStateException("运行终态未保存");
        if (checkpoint != null) saveCheckpoint(id, checkpoint);
        release(id);
    }

    private void saveCheckpoint(String id, Checkpoint checkpoint) {
        // 与成功终态一起提交，避免失败 Run 或旧边界覆盖有效摘要。
        RunEntity current = runs.getById(id);
        ContextCheckpointEntity saved = checkpoints.getById(current.getSessionId());
        int through = checkpoint.throughTurn();
        if (through >= current.getTurnNo() || through <= 0 || checkpoint.summary().isBlank()) {
            throw new IllegalArgumentException("无效的会话摘要边界");
        }
        if (saved != null && saved.getThroughTurn() >= through && saved.getFormatVersion() == CHECKPOINT_FORMAT
                && Objects.equals(saved.getAssetBuildId(), checkpoint.assetBuildId())) return;
        if (!runs.lambdaQuery().eq(RunEntity::getSessionId, current.getSessionId())
                .eq(RunEntity::getTurnNo, through).eq(RunEntity::getStatus, SUCCEEDED).exists()) {
            throw new IllegalArgumentException("会话摘要边界必须是成功轮次");
        }
        ContextCheckpointEntity row = mapping.toEntity(checkpoint, current.getSessionId(), CHECKPOINT_FORMAT);
        if (saved == null) checkpoints.getBaseMapper().insertOrRestore(row);
        else checkpoints.updateById(row);
    }

    @Transactional
    @Override
    public void fail(String id, String reason) {
        fail(id, reason, "");
    }

    @Transactional
    @Override
    public void fail(String id, String reason, String partial) {
        // 先锁定目标 Run，使失败状态、部分回答和释放会话一起提交。
        if (lockRun(id) != null && close(id, FAILED, reason, null)) {
            if (!partial.isEmpty()) {
                appendLocked(id, SessionMessage.assistant(partial, List.of()));
            }
            release(id);
        }
    }

    private boolean close(String id, String status, String reason, UUID assetBuildId) {
        return runs.lambdaUpdate().eq(RunEntity::getId, id).eq(RunEntity::getStatus, RUNNING)
                .set(RunEntity::getStatus, status).set(RunEntity::getFailure, reason)
                .set(assetBuildId != null, RunEntity::getAssetBuildId, assetBuildId)
                .set(assetBuildId != null, RunEntity::getAssetContextFormat, CHECKPOINT_FORMAT)
                .set(RunEntity::getEndedAt, Instant.now()).update();
    }

    private void release(String id) {
        sessions.lambdaUpdate().eq(SessionEntity::getActiveRunId, id)
                .set(SessionEntity::getActiveRunId, null).update();
    }

    @Transactional
    @Override
    public void recover() {
        if (leases.enabled()) {
            leases.recoverExpired();
            return;
        }
        // 单实例接收请求前，原子关闭上个进程的运行并清理占用。
        runs.lambdaUpdate().eq(RunEntity::getStatus, RUNNING).set(RunEntity::getStatus, FAILED)
                .set(RunEntity::getFailure, "服务中断，本轮已结束").set(RunEntity::getEndedAt, Instant.now()).update();
        sessions.lambdaUpdate().isNotNull(SessionEntity::getActiveRunId).set(SessionEntity::getActiveRunId, null).update();
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    @Override
    public Snapshot snapshot(String sessionId) {
        SessionEntity session = requireSession(sessionId);
        List<RunEntity> history = runs.lambdaQuery().eq(RunEntity::getSessionId, sessionId).orderByAsc(RunEntity::getTurnNo).list();
        Map<String, List<SessionMessage>> grouped = readMessages(history);
        List<RunView> views = history.stream().map(run -> mapping.toView(run, grouped.getOrDefault(run.getId(), List.of()))).toList();
        Binding binding = modelingSessions.binding(sessionId);
        // 写入核对记录与封存的聊天消息独立保存，后续编辑不能遮蔽较早的回执。
        List<LastEdit> editHistory = binding == null ? List.of() : edits.history(sessionId).stream()
                .map(entry -> new LastEdit(entry.runId(), entry.assistantSeq(), entry.callId(), entry.state(),
                        entry.candidateSha(), List.of(json.readValue(entry.paths(), String[].class)))).toList();
        LastEdit lastEdit = editHistory.isEmpty() ? null : editHistory.getLast();
        Modeling modeling = binding == null ? null : new Modeling(binding.baseBranch(), binding.baseSha(),
                binding.taskBranch(), binding.lastConfirmedSha(), editHistory.stream().anyMatch(edit -> PENDING.equals(edit.state())) ? PENDING : IDLE, lastEdit, editHistory);
        return new Snapshot(sessionId, session.getEnvironmentId(), session.getActiveRunId(), views,
                binding == null ? QA : MODELING, modeling);
    }

    private Map<String, List<SessionMessage>> readMessages(List<RunEntity> history) {
        if (history.isEmpty()) {
            return Map.of();
        }
        // 一次查询多个运行，组内保留消息位置。
        return messages.lambdaQuery().in(MessageEntity::getRunId, history.stream().map(RunEntity::getId).toList())
                .orderByAsc(MessageEntity::getSeq).list().stream().collect(Collectors.groupingBy(MessageEntity::getRunId,
                        Collectors.mapping(row -> json.readValue(row.getPayload(), SessionMessage.class), Collectors.toList())));
    }

    private SessionEntity requireSession(String id) {
        SessionEntity session = sessions.getById(id);
        if (session == null || !OWNER.equals(session.getAccountId())) {
            throw new SessionException(SessionException.Reason.NOT_FOUND, "会话不存在");
        }
        return session;
    }
}
