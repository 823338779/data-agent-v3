# 会话与运行期持久化存储拆分及语义化重构设计文档

## 1. 背景与意图

当前 [`PostgresConversationStore`](file:///home/antigravity/823338779/data-agent-v3/backend/app/src/main/java/com/dataagent/app/PostgresConversationStore.java) 注入了 9 个持久化与领域服务，同时承担了三块不同生命周期、不同调用方的职责，且其自身方法与 [`ConversationStore`](file:///home/antigravity/823338779/data-agent-v3/backend/runtime/src/main/java/com/dataagent/runtime/persistence/ConversationStore.java) 接口签名无法直观体现内部真实处理逻辑：

1. **方法命名抽象且隐藏关键副作用**：
   - `begin` 看不出内部依次执行了“锁定账号与会话、校验无活跃运行、恢复最新断点并修复失效的工作流暂停、校验待答问题回复、绑定 ODS/Git 资源构造 `RunContext`、创建 `chat_run` 并认领等待中工作流、落库用户消息与运行中节点事件”；
   - `finishCompleted` 通过可空的 `WorkflowPauseCommit` 把“保存公开回复与断点并完成 Run”和“将工作流切为 `WAITING`、记录等待节点事件、保存公开回复与断点并完成 Run”揉进同一入口；`finishIncomplete` 则看不出“不保存新断点、按需保存残余部分回复并终止当前运行中工作流”；
   - `startWorkflow` / `advanceWorkflow` / `completeWorkflow` 看不出除修改 `workflow_instance` 表外还会锁定活跃 Run 并往 `history_message` 表追加工作流节点进度事件；
   - `clear` 实际是在校验无活跃 Run 与待确认 Git 提交后软删除会话；`interruptActive` 实际是在应用冷启动时中断上次进程遗留的 `RUNNING` 工作流与 Run。
2. **平铺长参数掩盖业务语义**：
   - 多个方法重复传入 `(AccountIdentity identity, String runId, int messageSequence, int modelIteration, ...)`，在 `appendToolResult` 中更是出现三个相邻 `int`（`messageSequence`、`modelIteration`、`assistantMessageSequence`），调用处与实现处均难以一眼分辨各参数含义。
3. **读写职责与跨层关注点混杂在同一大类**：
   - 面向 HTTP 会话入口的受理/管理、面向详情接口的 `REPEATABLE_READ` 只读历史拼装（含旧版 `DbtModelingWorkflow` 节点输出补齐）、面向 `ChatRuntime` / `WorkflowRunner` 的运行期事件与终态提交全部耦合在一个 360+ 行的类中。

本次重构的意图：**在不改变任何数据库表结构、锁顺序、跨表事务边界与外部 API/SSE 行为的前提下，按“会话生命周期管理与轮次受理 / 只读历史视图查询 / 运行期执行持久化”拆分为三个职责单一的服务，并将所有接口与方法签名重塑为直白自解释的业务表达。**

---

## 2. 目标、非目标与反目标

### 目标
1. **按职责与读写边界一分为三**（统一归入 `com.dataagent.app.conversation` 包）：
   - `ConversationSessionService`：负责新对话轮次受理（`acceptChatTurn`）、最近会话列表、重命名、空闲会话删除（`deleteIdleConversation`）以及冷启动遗留运行中断（`interruptLeftoverRunsOnStartup`）。
   - `ConversationHistoryQueryService`：纯只读（`readOnly = true, isolation = Isolation.REPEATABLE_READ`）拼装 `ConversationHistoryView`，隔离当前挂起问题解析与旧版 `DbtModelingWorkflow` 输出兼容补齐。
   - `PostgresRunExecutionStore`：实现 `runtime` 层的 `RunExecutionStore`（替代原 `ConversationStore`），仅服务已受理活跃 Run 的消息、工具回执、工作流节点推进及终态/断点提交。
2. **方法签名直白体现内部处理动作，消除可空模式分支**：
   - 将原 `finishCompleted(..., WorkflowPauseCommit workflowPause)` 拆分为无工作流暂停的 `completeRunWithCheckpoint` 与带工作流暂停原子提交的 `pauseWorkflowAndCompleteRunWithCheckpoint`；
   - 将原 `finishIncomplete` 明确命名为 `abortRunWithoutCheckpoint`；
   - 工作流推进方法明确体现“更新工作流状态 + 记录历史节点事件”（如 `startWorkflowAndRecordRunningNode`）。
3. **收拢重复游标参数**：
   - 在 `model` 模块新增纯数据 `record` `RunMessageCursor(AccountIdentity identity, String runId, int messageSequence, int modelIteration)`，消除连续多 `int` 位置参数歧义。
4. **入口方法流程目录化**：
   - `acceptChatTurn` 与 `findConversationHistoryView` 内部按业务步骤拆分为清晰命名的私有方法；断点与等待工作流匹配/过期闭合逻辑提取到同包辅助类 `WorkflowPauseSupport`，并将 `RunContextFactory` 迁入 `com.dataagent.app.conversation` 包。
5. **彻底移除旧类型**：
   - 删除 `PostgresConversationStore` 与 `ConversationStore`，同步更新 `ChatService`、`ChatRuntime`、`RunExecution`、`RunPersistence`、`WorkflowRunner`、`ChatConfiguration` 及全部单元/集成测试。

### 非目标
- 不修改任何数据库表结构、Flyway 迁移脚本或 JSON 持久化编码格式。
- 不修改 HTTP 控制器路径、请求/响应 JSON 字段与 SSE 事件协议。
- 不修改 `persistence` 模块各 `*PersistenceService` 的 SQL 语义与锁粒度。

### 反目标
- **严禁破坏单方法原子事务边界**：不得把原本在同一 `@Transactional` 方法内完成的跨表写操作（如 `acceptChatTurn`、`pauseWorkflowAndCompleteRunWithCheckpoint`）拆成跨多个 Spring Bean 的嵌套事务调用。
- **严禁保留空壳门面类**：不得保留 `PostgresConversationStore` 作为转发层，避免继续维持大杂烩依赖入口。
- **严禁防御性编程或违反类型归属规范**：不添加多余空指针兜底，不在业务类中塞入内部类或嵌套 `record`。

---

## 3. 约束

### 3.1 仓库编码规范（`AGENTS.md`）
1. **禁止防御性编程**：信任内部不变量，前置条件不满足时直接抛出明确异常。
2. **直白清楚表达业务目的和逻辑**：类名、方法名、变量名及分段步骤直接对应真实业务动作，避免嵌套晦涩的长链式 Lambda。
3. **禁止使用 `var`** 声明任何 Java 变量（含生产代码与测试代码）。
4. **禁止内部类（Builder 除外）**：所有新增类、`record`、`enum`、`interface` 必须是独立文件中的顶层类型（生产代码与测试代码均遵守）。
5. **类型的 module 和 package 归属**：
   - 纯数据、无业务逻辑的 `record` 统一放在 `model` 模块 `com.dataagent.model.persistence` 包下；
   - 数据库 Entity 保留在 `persistence` 模块 `com.dataagent.persistence.entity` 包下；
   - 包含业务逻辑或具体实现的类型放在承担该职责的 `runtime` 或 `app` 模块对应业务包下。

### 3.2 事务与并发不变量
1. **不在模型流式调用或工具执行期间持有数据库事务**：每个存储方法均是独立短事务。
2. **加锁顺序保持不变**：`acceptChatTurn` 与 `deleteIdleConversation` 必须先锁账号（`userAccountPersistenceService.lock(userId)`），再锁会话（`chatSessionPersistenceService.lockAndGet/lock(userId, sessionId)`），防止并发死锁。
3. **只读历史快照隔离级别保持不变**：`ConversationHistoryQueryService.findConversationHistoryView` 必须保留 `@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)`，且只能调用无行锁的 `workflowInstancePersistenceService.findWaiting(userId, sessionId)`（不得使用带 `FOR UPDATE` 的 `waiting`）。
4. **中断保护保持不变**：`RunPersistence` 在写入工具回执与异常收尾（`abortRunWithoutCheckpoint`）时，继续保留 `runUninterruptibly` 临时清除并恢复线程中断标记的保护。

---

## 4. 方案对比与选型

1. **方案一：保持单类边界，仅做方法重命名、参数收拢与内部私有方法拆分**
   - 优点：外部调用与测试改动面最小。
   - 缺点：9 个依赖及“会话管理 + 只读历史回放/旧工作流补丁 + 运行期落库”三套无关逻辑仍堆在同一类中，类级认知负担未下降。
2. **方案二：按“会话管理与受理 / 历史只读查询 / 运行期执行持久化”拆分为三个聚焦类 + 语义化方法与游标参数收拢（已选定）**
   - 优点：顺着真实的读写边界与 `app` / `runtime` 分工彻底解耦，每个类依赖收敛至 5~8 个且职责唯一；方法签名直接揭示内部表变更与是否写入断点；跨表原子事务仍然各自内聚在单个 `@Transactional` 入口方法内，包括工作流暂停与主对话断点的原子提交。
   - 代价：`ChatService` 及直接获取 `PostgresConversationStore` Bean 的集成测试需同步切换为新组件。
3. **方案三：在方案二基础上，将 `runtime` 存储接口继续拆成 `ChatRunStore` 与 `WorkflowRunStore` 两个接口**
   - 缺点：工作流的“暂停”（`WorkflowPauseCommit`）与“运行异常收尾”必须在主对话终态事务中与 `ChatCheckpoint`、`ChatRun` 原子提交，拆成两个接口会导致工作流的“启动/推进”与“暂停/失败终止”分散在两个接口中，阅读工作流完整持久化生命周期时反而割裂。因此不采用。

用户已确认采用 **方案二**。

---

## 5. 详细设计

### 5.1 模块与类型变更总览

```text
backend/model
 └── com.dataagent.model.persistence
      └── RunMessageCursor.java            (新增顶层纯数据 record)

backend/persistence
 └── com.dataagent.persistence.entity
      └── ChatSessionEntity.java           (新增 toSummary() 转换方法)

backend/runtime
 ├── com.dataagent.runtime.persistence
 │    ├── ConversationStore.java           (删除)
 │    └── RunExecutionStore.java           (新增，语义化运行期持久化接口)
 ├── com.dataagent.runtime.agent
 │    ├── ChatRuntime.java                 (切换至 RunExecutionStore，显式分支调用完成/工作流暂停完成)
 │    ├── RunExecution.java                (切换至 RunExecutionStore)
 │    └── RunPersistence.java              (切换至 RunExecutionStore + RunMessageCursor，方法名语义化)
 └── com.dataagent.runtime.workflow
      └── WorkflowRunner.java              (切换至 RunExecutionStore 新方法名)

backend/app
 ├── com.dataagent.app
 │    ├── PostgresConversationStore.java   (删除)
 │    └── RunContextFactory.java           (迁入 com.dataagent.app.conversation)
 ├── com.dataagent.app.conversation
 │    ├── ConversationSessionService.java      (新增：会话管理、冷启动清理与新轮次受理)
 │    ├── ConversationHistoryQueryService.java (新增：纯只读 REPEATABLE_READ 历史视图拼装)
 │    ├── PostgresRunExecutionStore.java       (新增：RunExecutionStore 的 PostgreSQL 跨表事务实现)
 │    ├── RunContextFactory.java               (同包迁入，包级可见)
 │    └── WorkflowPauseSupport.java            (新增：包级无状态辅助类，统一外键关联等待工作流匹配与失效暂停闭合)
 ├── com.dataagent.app.api
 │    └── ChatService.java                 (注入 ConversationSessionService 与 ConversationHistoryQueryService)
 └── com.dataagent.app.config
      └── ChatConfiguration.java           (workflowRunner Bean 参数切换至 RunExecutionStore)
```

---

### 5.2 `model` 与 `persistence` 层设计

1. **`RunMessageCursor`**（`com.dataagent.model.persistence.RunMessageCursor`）
   ```java
   package com.dataagent.model.persistence;

   import com.dataagent.model.account.AccountIdentity;

   /** 定位一次活跃 Run 内当前落库消息的归属账号、运行 ID、消息序号与模型调用轮次。 */
   public record RunMessageCursor(
           AccountIdentity identity,
           String runId,
           int messageSequence,
           int modelIteration) {
   }
   ```
   （注：最新主干中 `AgentLoopState` 已内聚 `activeWorkflow` 快照链表指针、`AcceptedRun` 已精简为 `(RunContext context, AgentLoopState restoredChatState)`，因此无需额外定义中间恢复包装类型。）

2. **`ChatSessionEntity.toSummary()`**（`com.dataagent.persistence.entity.ChatSessionEntity`）
   - 在 `ChatSessionEntity` 上新增 `public ConversationSummary toSummary()`，返回 `new ConversationSummary(sessionId, title, getUpdatedAt(), gitSelection())`，供 `ConversationSessionService` 与 `ConversationHistoryQueryService` 直接复用。

---

### 5.3 `runtime` 层契约与调用方设计

#### 1. `RunExecutionStore`（`com.dataagent.runtime.persistence.RunExecutionStore`）

替代原 `ConversationStore`，每个方法名直接表明内部变更的数据与状态：

- `void startWorkflowAndRecordRunningNode(AccountIdentity identity, String sessionId, String runId, WorkflowSnapshot snapshot)`
  - 校验并锁定活跃 Run 归属 `sessionId`，创建 `RUNNING` 工作流实例并绑定到 `chat_run`，同时在历史表记录当前节点 `RUNNING` 进度事件。
- `WorkflowSnapshot advanceWorkflowAndRecordNodeEvents(AccountIdentity identity, String runId, WorkflowSnapshot current, WorkflowSnapshot next, WorkflowNodeProgress completedNode)`
  - 锁定活跃 Run，乐观锁推进工作流至下一节点快照，并在历史表依次追加 `completedNode` 与下一节点 `RUNNING` 事件，返回递增版本后的快照。
- `void completeWorkflowAndRecordNodeEvent(AccountIdentity identity, String runId, WorkflowSnapshot current, WorkflowSnapshot next, WorkflowNodeProgress completedNode)`
  - 校验 `next` 已到达 `WorkflowGraph.END` 且无待答问题，锁定活跃 Run，将工作流实例提交为 `COMPLETED` 并追加 `completedNode` 历史事件（不结束当前 Run）。
- `void recordCompressionEvent(AccountIdentity identity, String runId, int modelIteration, ContextCompression compression)`
  - 锁定活跃 Run，在历史表记录模型调用前的上下文压缩事件（不占用消息序号，因此不传 `RunMessageCursor`）。
- `void recordAssistantToolRequest(RunMessageCursor cursor, AssistantMessage message)`
  - 锁定活跃 Run，按 `cursor` 保存模型发出工具调用批次时的完整助手消息（`partial = false`）。
- `void recordToolResultReceipt(RunMessageCursor cursor, int originAssistantSequence, ToolResultPart receipt, long durationMs)`
  - 锁定活跃 Run，按 `cursor` 保存单条工具回执，关联发起批次的助手消息序号 `originAssistantSequence` 与耗时。
- `void completeRunWithCheckpoint(RunMessageCursor cursor, AgentLoopState checkpoint, AssistantMessage visibleReply)`
  - 锁定活跃 Run，在同一事务内保存公开回复（`partial = false`）、写入可恢复 `ChatCheckpoint`（含普通完成、主 Agent `ask_user` 待答或 `startWorkFlow` 启动确认待答），并将 `chat_run` 标记为 `COMPLETED`、刷新会话活跃时间。
- `void pauseWorkflowAndCompleteRunWithCheckpoint(RunMessageCursor cursor, AgentLoopState checkpoint, AssistantMessage visibleReply, WorkflowPauseCommit workflowPause)`
  - 校验 `workflowPause != null && workflowPause.next().pendingQuestion() != null`，锁定活跃 Run，在同一事务内将工作流实例切换为 `WAITING`（拿到递增版本后的 `saved` 快照）、通过 `checkpoint.setActiveWorkflow(saved)` 更新主状态链表指针以便 `chat_checkpoint.workflow_instance_id` 外键同步落库、追加 `saved` 节点 `WAITING` 历史事件、保存公开回复、写入 `ChatCheckpoint`，并将 `chat_run` 标记为 `COMPLETED`、刷新会话活跃时间。
- `void abortRunWithoutCheckpoint(RunMessageCursor cursor, ConversationRunStatus terminalStatus, String statusNote, AssistantMessage partialReply)`
  - 校验 `terminalStatus` 不是 `RUNNING` 或 `COMPLETED`，锁定活跃 Run，按需保存已流式输出的部分回复（`partial = true`），将该 Run 持有的 `RUNNING` 工作流标记为对应未完成状态（`ITERATION_LIMIT` 或 `FAILED`），不写入新 `ChatCheckpoint`，最后将 `chat_run` 标记为 `terminalStatus` 并刷新会话活跃时间。

#### 2. `RunPersistence`、`ChatRuntime`、`RunExecution`、`WorkflowRunner` 同步调整

- **`RunPersistence`**：
  - 持有 `RunExecutionStore`，内部通过 `currentCursor()` 统一构造 `new RunMessageCursor(context.identity(), context.runId(), progress.nextMessageSequence(), progress.modelCallCount())`。
  - 方法对应重命名为直白业务名：
    - `recordCompression(int iteration, ContextCompression compression)`（供 `RunExecution.reportCompression` 调用）
    - `public void recordAssistantToolRequest(AssistantMessage message)`（供 `ToolBatchExecutor` 与 `WorkflowNodeContext` 调用）
    - `public void recordToolReceipt(ToolBatchOrigin origin, ToolResultPart receipt, long durationMs)`（内部保留 `located(...)` 与 `runUninterruptibly(...)`）
    - `void completeRunWithCheckpoint(AgentLoopState chatState, AssistantMessage visibleReply)`
    - `void pauseWorkflowAndCompleteRunWithCheckpoint(AgentLoopState chatState, AssistantMessage visibleReply, WorkflowPauseCommit workflowPause)`
    - `void abortRunWithoutCheckpoint(ConversationRunStatus terminalStatus, String statusNote)`（内部读取 `progress.partialAssistantMessage()` 并保留 `runUninterruptibly(...)`）
- **`ChatRuntime`**：
  - 保留最新主干的 `executeTurn` 与带 `sameRunOrigin` 判断的 `visibleReply(runExecution, chatState, question)`；
  - `finishTurn` 不再向持久化层传递可空 `pauseCommit`，直接按 `pause == null` 分支：
    - `pause == null` → 调用 `runExecution.persistence().completeRunWithCheckpoint(chatState, visible)`；
    - `pause != null` → 调用 `runExecution.persistence().pauseWorkflowAndCompleteRunWithCheckpoint(chatState, visible, pause)` 并紧接发送 `runExecution.events().endActiveNode(WorkflowNodeStatus.WAITING, null)`。
  - `catch` 分支统一调用 `runExecution.persistence().abortRunWithoutCheckpoint(...)`。
  - `pendingToolCallId(AgentLoopState state)` 调用 `pending.pausedToolCall(state.lastAssistant()).id()`。
- **`WorkflowRunner`**：
  - 分别调用 `store.startWorkflowAndRecordRunningNode(...)`、`store.advanceWorkflowAndRecordNodeEvents(...)`、`store.completeWorkflowAndRecordNodeEvent(...)`。

---

### 5.4 `app` 层三个聚焦组件与辅助类设计（`com.dataagent.app.conversation`）

#### 1. `WorkflowPauseSupport`（包级无状态辅助类）
集中承载“`chat_checkpoint.workflow_instance_id` 外键指针”与“等待中工作流快照”的关联校验及过期修复规则，供 `ConversationSessionService` 与 `ConversationHistoryQueryService` 共用：
- `static boolean matchesWaitingWorkflow(String workflowInstanceId, WorkflowSnapshot waiting)`：校验 `waiting != null && workflowInstanceId != null && workflowInstanceId.equals(waiting.instanceId()) && waiting.pendingQuestion() != null`。
- `static AgentLoopState closeExpiredWorkflowPause(AgentLoopState state)`：当断点外键指向了工作流实例但对应的 `WAITING` 工作流已不存在或不匹配时，深拷贝状态、移除该工作流工具调用之后的尾部调用、补写 `"工作流暂停点已失效，无法恢复"` 工具回执，并同时清空 `pendingToolBatch` 与 `activeWorkflow`。

#### 2. `ConversationSessionService`（`@Service`，公开）
负责会话生命周期管理、冷启动清理与新轮次受理事务。公开方法与内部步骤结构：

- `@Transactional public AcceptedRun acceptChatTurn(AccountIdentity identity, ChatRequest request)`
  内部按 5 个直白步骤方法顺序编排，读入口即知全流程：
  1. `lockAccountAndEnsureIdleSession(userId, sessionId, userMessageText)`：锁定用户账号 → `createIfAbsent` 初始化会话标题 → `lockAndGet` 锁定会话行（不存在抛 404 `AccountException`）→ 校验无活跃 Run（存在抛 `ActiveConversationRunException`）。
  2. `restoreCheckpointAndLinkWaitingWorkflow(userId, sessionId)`：读取最新已完成断点及其 `workflowInstanceId` 外键并解码 `AgentLoopState`；若存在 `linkedWorkflowId`，使用带 `FOR UPDATE` 的 `workflowStore.waiting(userId, sessionId)` 锁定等待实例：匹配则调用 `state.setActiveWorkflow(waiting)` 挂接快照链表，不匹配则调用 `WorkflowPauseSupport.closeExpiredWorkflowPause(state)` 闭合过期暂停点。
  3. `validateQuestionReply(state, questionReply, userMessageText)`：直接通过 `state == null ? null : state.pendingQuestion()` 获取当前唯一待答问题，校验无待答时 `questionReply == null`、有待答时 `pendingQuestion.accepts(questionReply, userMessageText)`，不合法抛 `StaleQuestionReplyException`。
  4. `runContextFactory.create(identity, session, request, questionReply != null)` + `createRunAndClaimWaitingWorkflow(userId, sessionId, runId, state)`：绑定会话 ODS/Git 资源生成 `RunContext`，插入 `RUNNING` 态 `chat_run`；若 `state != null && state.inWorkflow()`，调用 `workflowStore.claim(...)` 认领执行权并将递增版本后的快照写回 `state.setActiveWorkflow(claimed)`。
  5. `recordAcceptedTurnHistory(userId, sessionId, runId, userMessageText, state)`：写入 `UserMessage`；若 `state != null && state.inWorkflow()` 则追加 `state.getActiveWorkflow().progress(WorkflowNodeStatus.RUNNING, null)` 节点事件；刷新会话 `updated_at`，最终返回 `new AcceptedRun(runContext, state)`。
- `public List<ConversationSummary> listRecentConversations(AccountIdentity identity)`：查询最近 50 条会话并映射 `ChatSessionEntity::toSummary`。
- `public void renameConversation(AccountIdentity identity, String sessionId, String title)`：更新标题，未命中抛 404 `AccountException`。
- `@Transactional public void deleteIdleConversation(AccountIdentity identity, String sessionId)`：锁定账号 → 锁定会话（未命中抛 404）→ 校验无活跃 Run（否则抛 `ActiveConversationRunException`）→ 校验无提交中 Git 变更集（否则抛 409 `COMMIT_PENDING` `AccountException`）→ 软删除会话。
- `@Transactional public void interruptLeftoverRunsOnStartup()`：依次调用 `workflowStore.interruptActive()` 与 `chatRunPersistenceService.interruptActive(ConversationRun.RESTART_NOTE)`。

#### 3. `ConversationHistoryQueryService`（`@Service`，公开）
只读查询会话完整历史视图，不持有任何写操作方法或账号/Git 锁依赖：
- `@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ) public Optional<ConversationHistoryView> findConversationHistoryView(AccountIdentity identity, String sessionId)`
  - 查询会话，不存在直接返回 `Optional.empty()`。
  - 读取最新已完成断点 `ChatCheckpointEntity`（解码 `AgentLoopState` 并取出 `linkedWorkflowId`）；若 `latest != null && linkedWorkflowId != null`，调用无锁 `workflowStore.findWaiting(userId, sessionId)`；读取 `loadRunsWithEvents(userId, sessionId)`（含 `backfillLegacyDbtWorkflowOutputs` 补齐旧版无节点事件的已完成 `dbt-modeling` 输出），最后交由纯函数 `buildHistoryView(session, runs, latest, linkedWorkflowId, waitingWorkflow, odsBindings.view(session))` 组装：
    - 仅当 `linkedWorkflowId != null && WorkflowPauseSupport.matchesWaitingWorkflow(linkedWorkflowId, waitingWorkflow)` 时执行 `latest.setActiveWorkflow(waitingWorkflow)`；
    - 通过 `latest == null ? null : latest.pendingQuestion()` 解析挂起问题；当 `pendingQuestion == null` 时，`pendingToolCallId` 与 `pendingToolOriginRunId` 均为 `null`；非空时通过 `pendingBatch.pausedToolCall(latest.lastAssistant()).id()` 与 `pendingBatch.origin().runId()` 提取。

#### 4. `PostgresRunExecutionStore`（`@Service`，公开，实现 `RunExecutionStore`）
仅注入 5 个运行期相关持久化服务（`ChatRunPersistenceService`、`ChatSessionPersistenceService`、`HistoryMessagePersistenceService`、`ChatCheckpointPersistenceService`、`WorkflowInstancePersistenceService`）：
- 实现 5.3 节定义的 9 个 `@Transactional` 方法。
- 私有辅助方法仅保留 3 个直白动作：
  - `lockActiveRunAndGetSessionId(UUID userId, String runId)`：调用 `chatRunPersistenceService.lockActive(userId, runId)`，为空抛 `IllegalStateException("运行不存在或已结束")`。
  - `appendAssistantHistoryMessage(UUID userId, String sessionId, String runId, int messageSequence, int modelIteration, AssistantMessage message, boolean partial)`：提取可见 `ReasoningPart` 文本并落库助手消息。
  - `markRunFinishedAndTouchSession(UUID userId, String sessionId, String runId, ConversationRunStatus status, String note)`：更新 `chat_run` 终态并刷新 `chat_session.updated_at`。

#### 5. `ChatService` 与 `ChatConfiguration`
- `ChatService` 改为注入 `ConversationSessionService` 与 `ConversationHistoryQueryService`，不再引用任何底层 Store：
  - `interruptPreviousRuns()` → `sessionService.interruptLeftoverRunsOnStartup()`
  - `stream(...)` → `sessionService.acceptChatTurn(identity, request)`
  - `recent(...)` → `sessionService.listRecentConversations(identity)`
  - `history(...)` → `historyQueryService.findConversationHistoryView(identity, sessionId).map(ConversationViewMapper::from)`
  - `rename(...)` → `sessionService.renameConversation(identity, sessionId, title)`
  - `clearMemory(...)` → `sessionService.deleteIdleConversation(identity, sessionId)`
- `ChatConfiguration.workflowRunner(...)` 第一个参数类型改为 `RunExecutionStore`。

---

### 5.5 测试迁移与验证策略

1. **契约单元测试**：
   - 将原 `com.dataagent.app.PostgresConversationStoreContractTest` 迁移为 `com.dataagent.app.conversation.ConversationPersistenceContractTest`：
     - 校验 `WorkflowInstancePersistenceService.findWaiting` 无锁查询方法与 `INCOMPLETE_TARGET_STATUSES`；
     - 校验 `RunExecutionStore` 不存在脱离终态提交的独立 `pauseWorkflow` 方法；
     - 校验 `ConversationHistoryQueryService.findConversationHistoryView` 带有 `@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)`；
     - 校验 `WorkflowPauseSupport.matchesWaitingWorkflow` 的四种匹配/不匹配情形；
     - 校验 `ConversationSessionService.acceptChatTurn` 返回 `AcceptedRun` 且不依赖 `Consumer` 参数。
2. **Runtime 与 Workflow 测试替身**：
   - `RecordingConversationStore` 重命名为 `RecordingRunExecutionStore` 并实现 `RunExecutionStore`（保持 `writes` 记录格式与现有测试断言兼容，同步更新 `RunPersistenceTest`、`ChatRuntimeTest`、`AgentExtensionsTest`、`MemoryBatchTest`、`ConversationSummarizerTest`）。
   - `WorkflowTestConversationStore` 重命名为 `WorkflowTestRunExecutionStore` 并实现 `RunExecutionStore`（同步更新 `DbtModelingWorkflowTest`、`ExplorationWorkflowsTest`）。
3. **持久化集成测试（`PersistenceNamingIntegrationTest`）**：
   - 将测试中获取的 `PostgresConversationStore` 按调用职责替换为 `ConversationSessionService`、`ConversationHistoryQueryService` 与 `PostgresRunExecutionStore`（或 `RunExecutionStore`）；
   - `renamedServicesWireWithoutDuplicateBeans` 中校验 `context.getBeansOfType(RunExecutionStore.class).size() == 1`；
   - 手动 `new ChatService(...)` 的两处测试同步传入 `ConversationSessionService` 与 `ConversationHistoryQueryService`。

---

## 6. 留给实现者（Builder）的细节

- 私有子方法的具体参数排列与局部变量命名（只要遵守无 `var`、无防御性冗余判空、业务语义直白即可）。
- Javadoc 注释的具体措辞（保留原有关键设计原因说明，例如 PostgreSQL `REPEATABLE_READ` 避免 `SERIALIZABLE` 40001 冲突的注释、冷启动保留 `WAITING` 工作流的注释）。
