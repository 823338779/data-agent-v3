# ReAct 与 Workflow 平级解耦设计文档（极简终版）

## 1. 背景与意图

当前运行时采用“Workflow 作为主 Agent 可暂停工具”的嵌套结构，并在工具批次中断时试图跨轮续跑剩余工具调用，导致：

- 主 [`ReactAgent`](file:///home/antigravity/823338779/data-agent-v3/backend/runtime/src/main/java/com/dataagent/runtime/agent/ReactAgent.java) 在 [`ToolBatchExecutor`](file:///home/antigravity/823338779/data-agent-v3/backend/runtime/src/main/java/com/dataagent/runtime/toolexecutor/ToolBatchExecutor.java) 中同步嵌套调用 [`WorkflowRunner`](file:///home/antigravity/823338779/data-agent-v3/backend/runtime/src/main/java/com/dataagent/runtime/workflow/WorkflowRunner.java)，[`RunWorkflowTrack`](file:///home/antigravity/823338779/data-agent-v3/backend/runtime/src/main/java/com/dataagent/runtime/agent/RunWorkflowTrack.java) 持有 3 个可变字段跨 6 个类读写。
- 为了支持中断后继续执行同批次剩余工具，引入了 `RESUME_REMAINING_TOOLS` 状态、`allowedToolNames` 跨轮快照、`ToolScopeChangedException`、`rejectWorkflowResume` 以及 `checkpointAfterChatAnswer` 中间断点。
- 外部用户答复在受理层与执行层被拆成“主 Agent / Workflow”两套校验与构造逻辑，且 `UserAnswer` 被多余地序列化进 `WorkflowSnapshot`。

本次重构的目标：**在无需兼容历史快照数据的前提下，彻底拉平架构，做到“单运行时、平级双引擎、外部答复完全归一、中断即截断批次”**，让代码结构极简、职责单一、高可读。

## 2. 目标、非目标与反目标

### 目标
1. **单运行时 + 平级双引擎**：[`ChatRuntime`](file:///home/antigravity/823338779/data-agent-v3/backend/runtime/src/main/java/com/dataagent/runtime/agent/ChatRuntime.java) 作为唯一运行时，平级调度 `ReactAgent` 与 `WorkflowRunner`；`ReactAgent` 与 `ToolBatchExecutor` 彻底移除对 `WorkflowRunner` 的依赖。
2. **外部用户答复完全归一**：无论是主 Agent 的 `ask_user` 还是 Workflow 的暂停提问，都在受理层 `PostgresConversationStore.acceptRun` 唯一校验一次、构造一次 `UserAnswer` 并通过 `AcceptedRun` 透传；执行层统一按 `ChatTurnResult` 收尾；移除 `WorkflowSnapshot.pendingAnswer`。
3. **中断即截断批次（策略 1）**：批次中遇到 `ask_user` 或 `startWorkFlow` 时挂起等待结果；恢复拿到结果后，为同批次中后续未执行的工具调用直接补写「已跳过」回执，不再用旧参数盲目续跑，立刻交回模型结合最新信息重新决策。
4. **大幅瘦身状态机与接口**：
   - 删除 `RunWorkflowTrack`；
   - 删除 `PendingToolBatch.allowedToolNames`、`ToolScopeChangedException`、`rejectWorkflowResume`、`checkpointAfterChatAnswer`；
   - `PendingToolBatch` 仅保留两种显式模式 `PendingBatchMode`（`AWAITING_USER_ANSWER`、`AWAITING_WORKFLOW`）；
   - `ConversationStore.startWorkflow` / `WorkflowInstancePersistenceService.start` 改为 `void`，消除 `WorkflowRunner.start` 中 `initial` / `current` 混淆。

### 非目标
- 不修改数据库表结构（`chat_sessions`、`chat_runs`、`workflow_instances`）与前端 SSE 协议。
- 不改变 `DbtModelingWorkflow` 的业务节点编排逻辑。
- **不兼容历史旧快照 JSON**。

### 反目标
- 不得把 `WorkflowRunner` 通过回调或接口间接塞回 `ToolBatchExecutor`。
- 不得在中断恢复时盲目用中断前的旧参数执行同批次尾部工具。
- 不得在运行期组件之间引入隐式可变共享状态。

## 3. 约束

- 严格遵守仓库 `AGENTS.md` 编码规范：
  - 禁止使用 `var` 声明 Java 变量。
  - 禁止防御性编程，直白清楚表达业务目的和逻辑。
  - 禁止内部类（Builder 除外），所有新增 record / enum / class 均为独立文件中的顶层类型。
  - 纯数据、无业务逻辑的 record / enum 放在 `model` 模块的 `com.dataagent.model.<使用域>` 包中。

## 4. 方案对比与选型

1. **ReAct × Workflow 编排**：选定 **方案 A（单运行时顶层平级调度 / Handoff + 工作流完成后交回主 Agent 总结）**，舍弃方案 B（可挂起工具嵌套，双层状态机复杂度未消除）与方案 C（显式模式切换，破坏自然对话触发体验）。
2. **中断型工具后续调用处理**：选定 **策略 1（中断即截断，尾部补跳过回执交回模型重决策）**，舍弃策略 2（断点续跑队列，引入跨轮工具范围校验与过期参数风险）与策略 3（同批次重排，破坏顺序与写操作安全）。

## 5. 详细设计

### 5.1 端到端控制流

```text
外部请求 (userInput, questionReply)
  │
  ▼
【受理层：PostgresConversationStore.acceptRun】— 唯一校验与构造点
  1. resolvePendingQuestion() 提取当前唯一 PendingQuestion（WAITING 工作流 或 chatState 待答 ask_user）
  2. 统一校验 pendingQuestion.accepts(questionReply, userInput)，不匹配抛 StaleQuestionReplyException
  3. 统一构造一次 UserAnswer（无待答则为 null）
  4. 若存在 WAITING 工作流，workflowStore.claim() 将状态改为 RUNNING（不再写入 pendingAnswer）
  5. 返回 AcceptedRun(runContext, chatState, claimedWorkflow, pendingAnswer)
  │
  ▼
【唯一运行时：ChatRuntime.run】
  ├─ 归属 Workflow (claimedWorkflow != null)
  │    └─► WorkflowRunner.resume(runExecution, claimedWorkflow, answer)
  │          ├─ 仍暂停 (PAUSED)    ──► 返回 ChatTurnResult.awaitingWorkflow(pauseCommit)
  │          └─ 已完成 (COMPLETED) ──► agent.resumeAfterWorkflow(runExecution, chatState, result, durationMs)
  │                                    （回填 startWorkFlow 回执 + 跳过同批尾部调用 → 主 Agent 生成总结）
  │                                    （若总结中再次触发 startWorkFlow，循环进入同一驱动闭环）
  │
  └─ 归属主 Agent (claimedWorkflow == null)
       ├─ answer == null 时向 chatState 追加 UserMessage(userInput)
       └─► agent.run(runExecution, chatState, answer, ReactRunScope.root())
             ├─ 普通完成 / ask_user ──► 返回 ChatTurnResult(chatState.pendingQuestion(), null)
             └─ 触发 startWorkFlow ───► WorkflowRunner.start(...) 进入同一工作流驱动闭环
  │
  ▼
【统一出口：ChatRuntime.finishTurn】
  visibleReply(chatState, turnResult.pendingQuestion())
    → persistence.finishCompleted(chatState, visible, turnResult.pauseCommit())
    → 若 pauseCommit != null，推送 WAITING 节点事件
    → 推送 modelCompleted + complete
```

### 5.2 模型层设计（`model` 模块，全部为独立顶层文件）

1. **`AcceptedRun`**（`com.dataagent.model.agent.AcceptedRun`）
   - `(RunContext context, AgentLoopState restoredChatState, WorkflowSnapshot claimedWorkflow, UserAnswer pendingAnswer)`。
2. **`ReactRunScope`**（`com.dataagent.model.agent.ReactRunScope`）
   - `(String workflowName, String nodeVisitId)`；提供 `root()`、`workflowNode(WorkflowSnapshot)`、`isRoot()`、`inWorkflow()`。
3. **`ReactRunResult`**（`com.dataagent.model.agent.ReactRunResult`）
   - `(StartWorkflowResult workflowHandoff)`；提供 `finished()`、`handoff(StartWorkflowResult)`、`isWorkflowHandoff()`。
4. **`ChatTurnResult`**（`com.dataagent.model.agent.ChatTurnResult`）
   - `(PendingQuestion pendingQuestion, WorkflowPauseCommit pauseCommit)`；提供 `completed()`、`awaitingChat(PendingQuestion)`、`awaitingWorkflow(WorkflowPauseCommit)`。
5. **`WorkflowExecutionResult`**（`com.dataagent.model.workflow.WorkflowExecutionResult`）
   - `(WorkflowPauseCommit pauseCommit, String result)`；提供 `paused(WorkflowPauseCommit)`、`completed(String)`、`isPaused()`、`workflowInstanceId()`。
6. **`WorkflowSnapshot`**（`com.dataagent.model.workflow.WorkflowSnapshot`）
   - 移除 `pendingAnswer` 字段及相关 JSON 编解码。
7. **`PendingBatchMode` 与 `PendingToolBatch`**（`com.dataagent.model.chat`）
   - 顶层枚举 `PendingBatchMode`：`AWAITING_USER_ANSWER`、`AWAITING_WORKFLOW`。
   - `PendingToolBatch(PendingBatchMode mode, PendingQuestion pendingQuestion, List<ToolResultPart> completedReceipts, ToolBatchOrigin origin, String fromWorkflowInstanceId)`：
     - 移除 `allowedToolNames`、`hasRemainingToolsAfterAnswer()`、`verifyForAnswerClaim(...)`。
     - 提供 `withWorkflowInstanceId(String)` 与统一的 `pausedToolCall(AssistantMessage batch)`。
8. **删除 `ToolScopeChangedException`**（`com.dataagent.model.exception.ToolScopeChangedException`）。

### 5.3 核心运行期与持久化组件职责

1. **删除 `RunWorkflowTrack`**：
   - `RunExecution` 只持有 `context`、`progress`、`events`、`persistence`，构造方法不再接收 `claimedWorkflow`。
2. **`ReactAgent`（纯净 ReAct 引擎）**：
   - `ReactRunResult run(RunExecution runExecution, AgentLoopState state, UserAnswer answer, ReactRunScope scope)`。
   - `ReactRunResult resumeAfterWorkflow(RunExecution runExecution, AgentLoopState state, String workflowResult, long durationMs)`：回填 `startWorkFlow` 回执并跳过同批尾部调用，随后执行标准 ReAct 循环生成最终总结。
   - 不依赖 `WorkflowRunner`；`ModelStreamCaller` 与 `ConversationSummarizerHook` 直接接收 `ReactRunScope`。
3. **`ToolBatchExecutor`（纯净工具批执行器）**：
   - 不依赖 `WorkflowRunner`，只接收 `ReactRunScope`。
   - 遇到 `AwaitUserInputResult`：写入 `PendingToolBatch(AWAITING_USER_ANSWER, ...)`，返回 `ReactRunResult.finished()`。
   - 遇到 `StartWorkflowResult`：写入 `PendingToolBatch(AWAITING_WORKFLOW, ...)`，返回 `ReactRunResult.handoff(start)`。
   - 恢复 `ask_user`（`resume(UserAnswer answer)`）与恢复 `startWorkFlow`（`completeWorkflowCall(String result, long durationMs)`）共用同一个 `finishPausedBatch(...)` 闭合方法：
     1. 提交当前暂停工具的回执；
     2. 遍历同批次剩余工具调用，统一写入跳过回执（`"因前序工具中断了本批次，本调用未执行，请结合最新结果决定是否重新调用"`，`TOOL_SKIPPED = "true"`）；
     3. 清空 `pendingToolBatch`，将完整 `ToolResponseMessage` 追加到 `state`，交回下一轮模型决策。
4. **`WorkflowRunner` 与 `WorkflowGraph`（纯净图驱动器）**：
   - `start(RunExecution, StartWorkflowResult, String userInput)`：只保留单一 `WorkflowSnapshot snapshot`，调用 `void store.startWorkflow(...)`，再进入 `drive(runExecution, snapshot, null)`。
   - `resume(RunExecution, WorkflowSnapshot claimed, UserAnswer answer)`：直接进入 `drive(runExecution, claimed, answer)`，首个节点消费 `answer`，后续节点传 `null`。
   - `WorkflowGraph.step(WorkflowSnapshot, UserAnswer, RunExecution)`：人工节点与子 Agent 节点直接消费入参 `answer`；子 Agent 节点调用 `agent.run(runExecution, state, answer, ReactRunScope.workflowNode(snapshot))`。
5. **持久化接口精简**：
   - `ConversationStore.startWorkflow`、`PostgresConversationStore.startWorkflow`、`WorkflowInstancePersistenceService.start` 改为 `void`。
   - 删除 `ConversationStore.rejectWorkflowResume`、`PostgresConversationStore.rejectWorkflowResume`、`RunPersistence.rejectWorkflowResume`。
   - `WorkflowInstancePersistenceService.claim` 移除 `UserAnswer` 参数。
   - `PostgresConversationStore` 删除 `checkpointAfterChatAnswer`，收口 `resolvePendingQuestion(...)` 供 `acceptRun` 与会话详情查询共用。

## 6. 留给实现阶段的细节

- 同步更新 `model`、`persistence`、`runtime`、`app` 模块中的单元测试，删除已废弃的旧快照兼容与 `ToolScopeChangedException` / `rejectWorkflowResume` 测试用例，补充策略 1（中断截断 + 尾部跳过回执）和顶层 Handoff 恢复用例。
