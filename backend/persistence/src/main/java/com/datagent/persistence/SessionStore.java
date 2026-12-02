package com.datagent.persistence;

import com.datagent.model.Message;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.Getter;

/** 会话、轮次及其事务操作的业务接口。 */
public interface SessionStore {
    /** 单用户登录账号的稳定主键。 */
    String OWNER = "owner";
    /** 一轮开始时固定的会话绑定和最近成功图版本。 */
    record GraphRun(String runId, String sessionId, String accountId, String loginName, String agentKey, String mode,
                    UUID environmentId, Binding binding, String checkpointId, int turn, Message user) {}
    GraphRun graphRun(String runId);
    GraphRun openTurn(String sessionId, Message user);
    void recordInput(GraphRun invocation);
    ReplyCommit prepareGraphReply(String runId, Message reply);
    ReplyCommit commitGraphReply(String runId, Message reply, Checkpoint summary, UUID build, String checkpointId);

    String RUNNING = "RUNNING";
    String SUCCEEDED = "SUCCEEDED";
    String FAILED = "FAILED";
    String STEER_LIMIT = "STEER_LIMIT", STEER_CLOSED = "STEER_CLOSED", ID_REUSED = "ID_REUSED";
    String LIMIT = "LIMIT", TERMINAL = "TERMINAL";

    /** 一轮的显示内容，消息位置即运行内序号。 */
    record RunView(String id, int turnNo, String status, String failure, Instant startedAt, Instant endedAt,
                          List<Message> messages, boolean canSteer, String steerCloseReason, List<SteerReceipt> steers) {}
    /** 客户端按消息序号和 Run 状态推导收件显示。 */
    record SteerReceipt(String runId, UUID clientMessageId, String message, String runStatus, Integer messageSeq) {}
    record SteerAcceptance(SteerReceipt receipt, boolean created) {}
    record SteerDrain(List<SteerReceipt> incorporated, boolean closedAtLimit) {}
    record ReplyCommit(int messageSeq, boolean terminal) {}

    @Getter
    final class SteerRejected extends RuntimeException {
        /** HTTP 可稳定匹配的业务错误码和关闭原因。 */
        private final String code;
        private final String reason;

        public SteerRejected(String code, String reason) {
            super(code);
            this.code = code;
            this.reason = reason;
        }
    }
    /** 单个事务快照中的活动运行与全部历史。
     * @param environmentId 创建时绑定的环境，旧会话为空
     */
    String QA = "QA", MODELING = "MODELING", TASK_PREFIX = "agent/", IDLE = "IDLE", PENDING = "PENDING";

    /** 固定的建模来源，仅供服务端使用。 */
    record Binding(String id, String repository, String baseBranch, String baseSha, String lastConfirmedSha, boolean branchReady) {
        public String taskBranch() { return TASK_PREFIX + id; }
    }
    /** 浏览器可见的建模版本和写入状态。 */
    record Modeling(String baseBranch, String baseSha, String taskBranch, String lastConfirmedSha, String writeState, LastEdit lastEdit,
                    /** 按原运行与消息序号展示已核对的所有写入。 */ List<LastEdit> receipts) {}
    /** 最近一次远端操作的核对结果。 */
    record LastEdit(String runId, int assistantSeq, String callId, String state, String commitSha, List<String> paths) {}
    record Snapshot(String sessionId, UUID environmentId, String activeRunId, List<RunView> runs, String mode, Modeling modeling) {
        public Snapshot(String sessionId, UUID environmentId, String activeRunId, List<RunView> runs) {
            this(sessionId, environmentId, activeRunId, runs, QA, null);
        }
    }

    /** 侧栏中的会话摘要。
     * @param id 用于打开会话详情的标识
     * @param title 首条提问的前 80 个字符
     * @param updatedAt 会话最近一次活动时间
     */
    record RecentSession(String id, String title, Instant updatedAt) {}

    /** 工具执行锁中的运行归属和状态，environmentId 取自该运行所属会话。 */
    record ToolRunGuard(/** 运行所属会话，用于绑定只读游标。 */ String sessionId,
                        String agentKey, UUID environmentId, boolean active, boolean pending) {}

    /** 新一轮的模型材料和对应持久化边界。 */
    record ContextInput(int turn, Message user, Checkpoint checkpoint, List<RunView> history,
                        /** 读取资产时必须核验的会话环境。 */ UUID environmentId,
                        /** 带资产证据的历史轮次及其构建标识。 */ Map<Integer, UUID> assetBuilds) {}
    /** 已成功历史的摘要。 */
    record Checkpoint(int throughTurn, String summary, /** 摘要中资产证据的构建标识。 */ UUID assetBuildId) {
        public Checkpoint(int throughTurn, String summary) { this(throughTurn, summary, null); }
    }

    List<RecentSession> recent(String agentKey);

    default String createSession(String agentKey, UUID environmentId) {
        return createSession(agentKey, environmentId, OWNER);
    }

    String createSession(String agentKey, UUID environmentId, String loginName);

    String beginRun(String sessionId, String userText);

    void countModelCall(String runId, boolean summary);

    void addTokens(String runId, Long input, Long output);

    int append(String id, Message message);

    SteerAcceptance acceptSteer(String sessionId, String runId, UUID clientMessageId, String text);

    SteerDrain drainSteers(String runId, boolean lastBusinessRequest);

    ReplyCommit commitTextReply(String runId, Message reply, Checkpoint checkpoint);

    ReplyCommit commitTextReply(String runId, Message reply, Checkpoint checkpoint, UUID assetBuildId);

    String memoryOwner(String runId);

    ToolRunGuard lockToolRun(String runId);

    Message recordedToolResult(String runId, int assistantSeq, Message.ToolCall call);

    ContextInput context(String id);

    ContextInput context(String id, boolean useCheckpoint);

    void finish(String id, Message answer);

    void finishWithContext(String id, Message answer, Checkpoint checkpoint);

    void fail(String id, String reason);

    void fail(String id, String reason, String partial);

    void recover();

    Snapshot snapshot(String sessionId);
}
