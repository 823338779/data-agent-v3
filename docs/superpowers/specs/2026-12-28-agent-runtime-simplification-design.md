# Agent Runtime 简化与架构收口设计文档

## 1. 背景与目标

当前 Agent 运行时已经具备 ReAct 对话、可暂停工作流（Workflow as a Pausable Tool）、展示轨与恢复轨分离、短事务边界等良好基础，但在演进中积累了 6 类结构性复杂点：
1. 工作流暂停分两次事务双写 `workflow_instance` 与 `chat_checkpoint`，导致跨表不一致修补、`SERIALIZABLE` 只读查询和冷启动孤儿扫描；
2. `chat_checkpoint` 每轮全量追加存储但只读最新一条，且普通 `ask_user` 领取时借旧 `run_id` 插入兜底行；
3. `dbt-modeling` / `ODS` 与 `MemoryTool` 的具体业务硬编码渗入通用 `runtime` 内核，而模型幻觉调用其他未授权工具直接抛异常打崩整轮 Run；
4. 工作流子 Agent 在实时 SSE 与刷新历史视图中的展示不一致，且两个迭代计数器存在错位；
5. 工作流节点依赖 `WorkflowPausedException` 异常重入回放，导致节点编写者必须手写重入判断；
6. 缺少 SSE 断连取消通路（`CANCELLED` 为死状态），且本次相关模块混用 Fastjson2 / Jackson 3 / Spring AI `JsonHelper`，并残留 4 处未使用死代码。

### 目标
- 保持对外 HTTP / SSE 协议及前端交互 **100% 兼容**，不引入前端改动。
- 保留当前工作区已有的未提交变更（`MemoryTagsHook`、`V35` 等）。
- 严格遵守 `AGENTS.md` 编码规范：禁止防御性编程、直白表达业务目的、禁止 `var`、禁止内部类（Builder 除外）、纯数据模型放 `model` 模块、数据库 Entity 留 `persistence` 模块。

### 非目标
- 不重构与 Agent 运行时无关的模块（如 `knowledge`、`account`、`sandbox`、`git` 底层实现）。
- 不增加时间旅行/多分支历史快照回溯能力。
- 不做 SSE 断连取消通路（`CANCELLED`），不在本次范围内统一 JSON 库或清理与 1-4 无关的死代码（已按用户确认收敛至 3.1 - 3.4 四项）。

---

## 2. 方案对比与选型

- **方案 A（已选定）：彻底收口 + Flyway `V36` 迁移**
  - 通过 `V36` 将 `chat_checkpoint` 收缩为每会话单行，合并工作流暂停与 `finishCompleted` 事务，同步升级 Runtime 解耦、结构化 Workflow DSL、视图一致性、取消通路及局部 JSON 统一。
  - 代价：需同步更新锁定旧快照格式/多行插入的测试。
- **方案 B（未采纳）：不动表结构仅做代码层重构**
  - 无法根治 `chat_checkpoint` 全量膨胀和旧 `run_id` 覆写语义，简化收益不足。

---

## 3. 分模块详细设计

### 3.1 快照存储收敛与单事务暂停提交

#### 3.1.1 Flyway `V36__single_session_checkpoint.sql`
- 保留 `chat_checkpoint` 既有表名与列结构（`checkpoint_id`、`user_id`、`session_id`、`run_id`、`model_messages`、`pending_question`、`business_data` 与审计/软删除列）。
- 迁移步骤：
  1. 清理每个 `(user_id, session_id)` 下除“最新一条有效快照”之外的未删除历史行（优先按属于 `COMPLETED` Run 的最大 `checkpoint_id` 选择；若该会话尚无 `COMPLETED` Run，则保留最大 `checkpoint_id` 行）。
  2. 删除旧索引 `chat_checkpoint_latest`。
  3. 创建部分唯一索引：`CREATE UNIQUE INDEX chat_checkpoint_one_per_session ON chat_checkpoint(user_id, session_id) WHERE NOT is_deleted;`

#### 3.1.2 `ChatCheckpointPersistenceService`
- `put(UUID userId, String sessionId, String runId, AgentState state)`：按 `(user_id, session_id)` 查询未删除行，存在则原位更新 `runId` 与三列 JSONB；不存在则插入新行。
- `getLatestCompleted(UUID userId, String sessionId)`：使用单条 SQL 查询（按 `user_id`、`session_id` 过滤，并用 `EXISTS` 关联 `chat_run` 确认对应 `run_id` 状态为 `COMPLETED` 且未软删除），不再先加载全量 `completedRunIds` 列表拼 `IN (...)`。

#### 3.1.3 合并工作流暂停与终态提交
- 新增顶层数据模型 `com.dataagent.model.workflow.WorkflowPauseCommit(WorkflowSnapshot current, WorkflowSnapshot next)`。
- `WorkflowRunner.drive(...)` 遇到暂停时不再单独调用 `store.pauseWorkflow(...)`，而是将 `new WorkflowPauseCommit(current, next)` 记录到 `RunState`，直接返回 `WorkflowExecutionResult.paused(next.instanceId(), next.pendingQuestion())`。
- 从 `ConversationStore` 删除 `pauseWorkflow(...)` 方法。
- `ConversationStore.finishCompleted(...)` 增加参数 `WorkflowPauseCommit workflowPause`（普通对话或工作流完成时为 `null`）：
  - 在**同一个 `@Transactional` 事务**内依次执行：
    1. 若 `workflowPause != null`，调用 `workflowStore.finish(identity, runId, workflowPause.current(), workflowPause.next())`（乐观锁将 `RUNNING` 置为 `WAITING`）；
    2. 写入公开助手消息；
    3. 原位 Upsert `chat_checkpoint`；
    4. 将 `chat_run` 置为 `COMPLETED`。
- **随单事务原子化一并移除的复杂度**：
  - `PostgresConversationStore.getConversationHistoryView` 将 `isolation = Isolation.SERIALIZABLE` 降级为 `@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)`（在 PostgreSQL 中，只读 `REPEATABLE READ` 以单次 MVCC 快照保证 5 张表的跨表读取一致性，且不加 SSI 谓词锁、不会触发 `40001` 序列化冲突）；
  - `PostgresConversationStore.interruptActive` 移除 `waitingWithAbnormalOwner`、`hasMatchingCheckpoint`、`interruptWaiting` 孤儿清理逻辑（`WAITING` 仅随 `COMPLETED` Run 或 `rejectWorkflowResume` 产生，不再存在崩溃孤儿）；
  - `WorkflowInstanceStore.INCOMPLETE_TARGET_STATUSES` 收缩为 `List.of("RUNNING")`。
  - `WorkflowInstanceStore.encodeSnapshot` 不再在 `activeReact` 非空时于顶层重复序列化一份 `pending`，统一只在人工直接提问暂停时写入 `directQuestion`（解码时兼顾老数据或统一新字段，按 `V36` 或单版本格式收口；由于无线上存量等待实例迁移要求，统一使用清晰字段 `directQuestion` 与 `activeReact`）。

---

### 3.2 Runtime 业务解耦与未授权工具容错

#### 3.2.1 通用批次中止信号（移除 Runtime 中的 ODS / dbt 硬编码）
- 新增顶层数据模型：
  - `com.dataagent.model.tool.BatchStopSignal(String stopCode, String skipReason, boolean disableRootTools)`
  - `com.dataagent.model.tool.StopBatchResult(ToolResultPart receipt, BatchStopSignal signal)`，加入 `sealed interface ToolExecutionResult permits ToolReceiptResult, AwaitUserInputResult, StartWorkflowResult, StopBatchResult`。
- `ToolInterceptor` 增加 `ToolContext` 参数，签名更新为：
  `ToolExecutionResult interceptToolCall(AgentState state, ToolCall call, ToolContext toolContext, Function<ToolCall, ToolExecutionResult> next)`。
- `AgentTool` 新增上下文常量 `WORKFLOW_NAME = "runtime.workflowName"`；`ToolBatchExecutor` 构建 `ToolContext` 时，若 `runState.inWorkflow()` 则写入当前 `workflowName`。
- 新增业务侧拦截器 `com.dataagent.app.workflow.DbtOdsStopInterceptor implements ToolInterceptor`（`@Component`）：
  - 仅在 `toolContext` 中 `WORKFLOW_NAME` 为 `"dbt-modeling"`、工具名为 `ods_query`、执行结果 `receipt.isError()` 且 `odsError` 为 `ODS_SOURCE_REQUIRED` 或 `ODS_SOURCE_INVALID` 时，返回 `new StopBatchResult(receipt, code, "ODS 来源不可用，本批后续操作已跳过", true)`。
- Runtime 通用化：
  - `RunState` 移除 `odsStopped` / `stopForOds()`，改为 `BatchStopSignal batchStop` 与 `stopBatch(BatchStopSignal signal)`；
  - `AgentState` 新增 `String stopCode` 字段（仅内存节点内流转，或写入 `WorkflowNodeContext.stopCode()`，不污染主对话 `businessData`）；
  - `ToolBatchExecutor` 移除 `lostOdsSource`、`"dbt-modeling"`、`OdsQueryTool` 引用，统一处理 `StopBatchResult`：正常落库并推送触发中止的 `receipt`，设置 `state.setStopCode(stop.signal().stopCode())` 与 `runState.stopBatch(stop.signal())`，同批次剩余工具按 `signal.skipReason()` 生成 `TOOL_SKIPPED` 回执；
  - `ReactAgent` 循环条件改为 `state.getPendingToolBatch() == null && state.getStopCode() == null`，主 Agent 在 `root && runState.rootToolsDisabled()` 时工具集置空以仅输出最终说明；
  - `WorkflowNodeContext` 移除 `stoppedForOds()`，提供通用的 `stopCode()`（节点执行前/后保留本次停止码供条件边判断，`DbtModelingWorkflow.nextAfterOds` 据此判定停止原因）。

#### 3.2.2 Memory 写权限收口与未授权工具统一容错
- `ReactAgent.forNode(String name, String... excludedTools)` 统一排除 `StartWorkflowTool.NAME` 和所有 `MemoryTool.isWrite(toolName)` 工具。
- `ReactAgent.resolveTools()` 移除 `boolean inWorkflow` 参数及 `MemoryTool.isWrite` 特判。
- `ToolBatchExecutor` 移除 `deniedWorkflowWrite` 四处特判：
  - `execute` 与 `resume` 中不再用 `Assert.isTrue(allowed.contains(call.name()))` 直接抛异常打崩整轮 Run；
  - `invoke` 时若工具名不在 `allowed` 中（包括工作流中模型幻觉调用写记忆工具，或任意幻觉工具名），统一返回 `isError = true` 的 `ToolReceiptResult`（内容为清晰错误提示；若为被工作流排除的写记忆工具返回 `"Error: 工作流只能查询长期记忆"`，其余未授权工具返回 `"Error: 工具未提供或无权调用：" + call.name()`），让模型在同一轮 ReAct 中自我纠正。
  - 注意：`ToolBatchExecutor.resume` 对“挂起前原本允许、恢复后工具范围发生变化”的剩余工具仍保留 `ToolScopeChangedException` 校验，保护跨 Run 恢复的一致性。

---

### 3.3 工作流子 Agent 视图一致与迭代计数器修正

- **历史落库与实时 SSE 对齐**：
  - 在 `ToolBatchExecutor.execute` 调用 `runExecution.persistence().appendAssistant(runState, message)` 前，若 `runState.inWorkflow()` 为 `true`，仅保留 `reply.getToolCalls()` 构造不含 `ReasoningPart` 和 `TextPart` 的工具调用消息落库。
  - 效果：实时 SSE 与刷新后 `ConversationViewMapper` 渲染结果一致，只展示子 Agent 的工具卡片，不会出现“实时不展示、刷新全蹦出来”的割裂。
- **修正迭代计数器错位**：
  - `ToolBatchExecutor.executeRemaining` 向 `ToolContext` 放入 `AgentTool.MODEL_ITERATION` 时，改为传入 `runState.modelIteration()`（与历史消息 `HistoryMessages.MODEL_ITERATION` 完全一致）；`state.getAgentIteration()` 仅用于当前 Agent 实例的最大步数限制（`MAX_MODEL_ITERATIONS`）。

---

### 3.4 Workflow 结构化节点 DSL（移除异常重入）

- 删除 `com.dataagent.model.exception.WorkflowPausedException`。
- 在 `com.dataagent.runtime.workflow` 新增独立顶层节点契约（遵守禁止内部类规则）：
  - `WorkflowNode`（`sealed interface`，允许 `WorkflowAgentNode`、`WorkflowHumanNode`、`WorkflowActionNode`）
  - `WorkflowAgentNode`：持有 `ReactAgent agent`、`String instructionTemplate`、`String outputKey` 及可选 `Consumer<WorkflowNodeContext> afterComplete`；
  - `WorkflowHumanNode`：持有 `Function<WorkflowNodeContext, PendingQuestion> questionFactory` 与 `BiConsumer<WorkflowNodeContext, UserAnswer> answerHandler`；
  - `WorkflowActionNode`：持有 `Consumer<WorkflowNodeContext> action`。
- `WorkflowGraph` 提供三个直白注册方法：
  - `addAgentNode(String id, ReactAgent agent, String instructionTemplate, String outputKey)` 及带 `afterComplete` 重载；
  - `addHumanNode(String id, Function<WorkflowNodeContext, PendingQuestion> questionFactory, BiConsumer<WorkflowNodeContext, UserAnswer> answerHandler)`；
  - `addActionNode(String id, Consumer<WorkflowNodeContext> action)`。
- `WorkflowGraph.step(WorkflowSnapshot snapshot, RunExecution runExecution)` 直接按节点类型分支执行，**不再使用异常做暂停控制流**：
  - `WorkflowAgentNode`：首次进入渲染模板初始化消息运行子 Agent；恢复进入校验 `activeAgentName` 后携带 `answer` 恢复子 Agent；若 `state.getPendingToolBatch() != null` 直接返回等待快照，否则写入 `outputKey`（未中止时）、执行 `afterComplete`、按出边跳转下一节点；
  - `WorkflowHumanNode`：若 `snapshot.directQuestion() == null`，调用 `questionFactory` 生成问题并直接返回等待快照；若已存在 `directQuestion` 与 `answer`，校验答复并调用 `answerHandler`，清空问题与答复后按出边跳转下一节点；
  - `WorkflowActionNode`：直接执行 `action`，按出边跳转下一节点。
- 简化 `DbtModelingWorkflow`：
  - `spec` / `plan` / `draft` 改用 `addAgentNode`；
  - `review` 改用 `addHumanNode`，彻底去掉 `if (nodeContext.pendingQuestion() == null)` 重入分支；
  - `commit` 拆分为 3 个清晰节点：
    - `commit`（ActionNode）：发起提交并将状态写入 `businessData`；
    - `confirmCommit`（HumanNode，仅 `UNKNOWN` 时路由至此）：提示用户核实提交结果；
    - `lookupCommit`（ActionNode）：查询已发送修改集的最终状态，仍 `UNKNOWN` 则路由回 `confirmCommit`，确认后走向 `END`。
- `WorkflowSnapshot` 简化：
  - 移除冗余的 `activeVisitId`（`nodeVisitId` 已标识当次节点访问）；保留清晰字段 `instanceId`、`instanceVersion`、`workflowName`、`definitionVersion`、`nodeId`、`nodeVisitId`、`nodeState`、`activeAgentName`、`directQuestion`、`answer`。

---

### 3.5 / 3.6 已按用户范围收敛（本次不做）

- 原 3.5（SSE 断连取消通路）与原 3.6（独立死代码清理与 JSON 库局部统一）已按用户确认排除出本次实现范围；编解码继续沿用现有 Fastjson2。

---

## 4. 关键风险与验证重点

1. **软删除与 `chat_checkpoint` 单行约束**：`chat_session` 软删除 -> `chat_run` 软删除 -> 触发器按 `run_id` 软删除 `chat_checkpoint`。单行 Upsert 每次都会把 `chat_checkpoint.run_id` 更新为当前会话的最新 `run_id`，因此软删除会话时仍会精准级联软删除该唯一行。
2. **工作流二次暂停与跨 Run 恢复**：工作流首次暂停、第二次暂停、以及在 `resume` 阶段 `ToolScopeChangedException` 归还工作流（`rejectWorkflowResume`），均需单元测试与契约测试覆盖。
3. **编码规范核查**：全量检查新增与改动文件，确保无 `var`、无非 Builder 内部类、纯数据类均位于 `model` 模块。
