package com.datagent.persistence;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 会话、轮次及其事务操作的业务接口。 */
public interface SessionStore {
    /** 单用户登录账号的稳定主键。 */
    String OWNER = "owner";
    /** 一轮开始时固定的会话绑定和最近成功图版本。 */
    record GraphRun(String runId, String sessionId, String accountId, String loginName, String agentKey, String mode,
                    UUID environmentId, Binding binding, String checkpointId, int turn, SessionMessage user) {}
    GraphRun graphRun(String runId);
    GraphRun openTurn(String sessionId, SessionMessage user);
    void recordInput(GraphRun invocation);
    /** 在同一事务内记录最终回答、发布检查点并释放运行，返回回答的消息序号。 */
    int commitGraphReply(String runId, SessionMessage reply, Checkpoint summary, UUID build, String checkpointId);

    String RUNNING = "RUNNING";
    String SUCCEEDED = "SUCCEEDED";
    String FAILED = "FAILED";

    /** 一轮的显示内容，消息位置即运行内序号。读取旧图检查点时忽略已下线的界面字段。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record RunView(String id, int turnNo, String status, String failure, Instant startedAt, Instant endedAt,
                   List<SessionMessage> messages) {}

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
    /** 单个事务快照中的活动运行与全部历史。
     * @param environmentId 创建时绑定的环境，旧会话为空
     */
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
                        String agentKey, UUID environmentId, boolean active) {}

    /** 新一轮的模型材料和对应持久化边界。 */
    record ContextInput(int turn, SessionMessage user, Checkpoint checkpoint, List<RunView> history,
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

    int append(String id, SessionMessage message);

    String memoryOwner(String runId);

    ToolRunGuard lockToolRun(String runId);

    SessionMessage recordedToolResult(String runId, int assistantSeq, SessionMessage.ToolCall call);

    ContextInput context(String id);

    ContextInput context(String id, boolean useCheckpoint);

    void finish(String id, SessionMessage answer);

    void finishWithContext(String id, SessionMessage answer, Checkpoint checkpoint);

    void fail(String id, String reason);

    void fail(String id, String reason, String partial);

    void recover();

    Snapshot snapshot(String sessionId);
}
