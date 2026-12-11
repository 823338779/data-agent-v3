# Agent 运行时生命周期管理全面解析

本文档基于当前工程实现，系统阐述 Agent 运行时（`backend/runtime` 与 `backend/app` 持久化/工作流编排层）的完整生命周期管理机制，涵盖**受理与并发控制、ReAct 执行、中断与异常、恢复与继续、工作流步进、快照与持久化、以及扩展与上下文治理**。

---

## 1. 总体架构与核心组件地图

整个运行时由三层协同完成一次用户提问（一次 **Run**）：

```mermaid
flowchart TD
    UI["HTTP 与 SSE 请求 - ChatController"] --> CS["ChatService - 账号锁与事务受理"]
    CS --> WCR["WorkflowChatRuntime - 统一入口"]
    WCR --> PCS["PostgresConversationStore - 跨表短事务与落盘"]
    WCR -->|"无等待工作流"| RA["ReactAgent - 单实例单次受理"]
    WCR -->|"有等待工作流或聊天交接"| WD["WorkflowDriver - 单节点原子推进"]
    RA --> RL["ReactLoop - 流式推理与批次续跑"]
    WD --> WG["WorkflowGraph 与 WorkflowNodeContext"]
    WG -->|"ReAct 节点"| RL
    RL --> TBE["ToolBatchExecutor - 串行工具执行"]
    RL --> SH["SummarizationHook 与 SkillCatalogInterceptor"]
```

### 核心类速查

| 层次 | 核心类 | 职责 |
| --- | --- | --- |
| 入口与编排 | [ChatService.java](file:///Users/xunbao/IdeaProjects/agent-root/agent/backend/app/src/main/java/com/dataagent/app/api/ChatService.java) | 校验配置、加账号锁、组装工具上下文、在受理事务提交后再触发异步执行 |
| 入口与编排 | [WorkflowChatRuntime.java](file:///Users/xunbao/IdeaProjects/agent-root/agent/backend/app/src/main/java/com/dataagent/app/workflow/WorkflowChatRuntime.java) | 统一分发普通聊天、澄清恢复、工作流启动交接与工作流恢复 |
| ReAct 核心 | [ReactAgent.java](file:///Users/xunbao/IdeaProjects/agent-root/agent/backend/runtime/src/main/java/com/dataagent/runtime/agent/ReactAgent.java) | 校验工具唯一来源、冻结 Hook/Interceptor、受理 Run 并创建 `ReactLoop` |
| ReAct 核心 | [ReactLoop.java](file:///Users/xunbao/IdeaProjects/agent-root/agent/backend/runtime/src/main/java/com/dataagent/runtime/agent/ReactLoop.java) | 驱动模型流式调用、断点恢复、工具批次执行、工作流交接与终态收尾 |
| 工具执行 | [ToolBatchExecutor.java](file:///Users/xunbao/IdeaProjects/agent-root/agent/backend/runtime/src/main/java/com/dataagent/runtime/toolexecutor/ToolBatchExecutor.java) | 串行执行工具批次，把 `ask_user` / `startWorkFlow` 转为显式控制流结果 |
| 工作流引擎 | [WorkflowDriver.java](file:///Users/xunbao/IdeaProjects/agent-root/agent/backend/runtime/src/main/java/com/dataagent/runtime/workflow/WorkflowDriver.java) / [WorkflowNodeContext.java](file:///Users/xunbao/IdeaProjects/agent-root/agent/backend/runtime/src/main/java/com/dataagent/runtime/workflow/WorkflowNodeContext.java) | 按快照版本定位图，每次原子推进一个节点，处理人工审阅与节点内 ReAct 暂停 |
| 持久化协调 | [PostgresConversationStore.java](file:///Users/xunbao/IdeaProjects/agent-root/agent/backend/app/src/main/java/com/dataagent/app/PostgresConversationStore.java) | 所有跨表短事务入口：会话锁、Run 状态机、消息写入、快照落盘与冷启动清理 |
| 状态与快照 | [AgentState.java](file:///Users/xunbao/IdeaProjects/agent-root/agent/backend/runtime/src/main/java/com/dataagent/runtime/agent/AgentState.java) / [PendingToolBatch.java](file:///Users/xunbao/IdeaProjects/agent-root/agent/backend/model/src/main/java/com/dataagent/model/chat/PendingToolBatch.java) / [WorkflowSnapshot.java](file:///Users/xunbao/IdeaProjects/agent-root/agent/backend/model/src/main/java/com/dataagent/model/workflow/WorkflowSnapshot.java) | 运行期内存工作副本与可持久化恢复快照 |

---

## 2. 一次 Run 的受理、事务边界与并发控制

### 2.1 核心原则：绝不在模型或工具调用期间持有数据库事务

运行时把一次请求严格拆分为**同步短事务受理阶段**与**异步无长事务执行阶段**：

1. **同步受理阶段（`@Transactional`）**：
   - `ChatService.stream()` 先对账号行加锁（`accountService.lock(userId)`），读取该账号绑定的工具上下文（如 Git 仓库与平台凭证）。
   - 调用 `PostgresConversationStore.begin()`：
     - 若会话不存在则按首条提问创建会话，并对会话行加写锁（`chatSessionPersistenceService.lock`）；
     - 检查该会话是否存在 `RUNNING` 状态的活动 Run；若有则立即抛出 `ActiveConversationRunException`（**同一会话严格串行，不同会话可并发**）；
     - 读取最近一次成功提交的快照（`checkpoints.getLatestCompleted`）以及是否存在等待中的工作流实例（`workflowStore.waiting`）；
     - 若处于待答恢复状态，在同一事务内校验 `questionReply` 并完成待答领取（Claim）；
     - 登记一条新的 `RUNNING` 状态 Run，写入用户提问消息（`sequence = 0`），更新会话活跃时间。
2. **事务提交后再异步启动（`afterAdmissionCommit`）**：
   - `ChatService` 通过 `TransactionSynchronizationManager.afterCommit` 确保受理事务真正提交后，才把 `ReactLoop` 或 `WorkflowChatRuntime.drive` 投递到 `Schedulers.boundedElastic()`。
   - 这避免了异步线程在事务未提交时读不到新 Run 或触发锁等待。
3. **事件流与 Run 生命周期解耦**：
   - `ReactAgent.streamAdmitted` 与 `WorkflowChatRuntime.stream` 使用 `Sinks.many().unicast().onBackpressureBuffer()` 作为向前端推送 `AgentEvent` 的输出通道。
   - **Run 由受理后的后台任务驱动，不由前端 SSE 订阅生命周期驱动**——浏览器断开不会把正在落库的工具调用或状态机强行腰斩，后端仍会走完状态提交。

### 2.2 Run 状态机（`ConversationRunStatus`）

```mermaid
stateDiagram-v2
    [*] --> RUNNING : begin 受理登记
    RUNNING --> COMPLETED : 最终回答提交、ask_user 暂停或工作流到达等待点与结束节点
    RUNNING --> ITERATION_LIMIT : 耗尽 maxModelIterations
    RUNNING --> FAILED : 运行期异常或工具范围变更拒绝恢复
    RUNNING --> CANCELLED : 客户端取消
    RUNNING --> INTERRUPTED : 进程重启冷启动清理 interruptActive
```

> **注意**：普通聊天遇到 `ask_user` 暂停、或工作流到达人工审阅/等待点时，**当前这一次 Run 的状态是 `COMPLETED`**（因为本轮“提出问题并保存断点”已成功完成）；当用户回复问题时，会开启一条**新的 Run** 来领取断点并继续执行。

---

## 3. ReAct 主循环与显式控制流

### 3.1 `ReactLoop.iterate()` 单轮执行顺序

在 `modelIteration < agent.maxModelIterations` 范围内循环：

1. **前置模型钩子**：正序执行所有 `ModelHook.beforeModel(state, options, iterationContext)`（例如 `SummarizationHook` 评估 token 并压缩较早历史）。
2. **模型流式推理（`callModel` + `streamModel`）**：
   - 将 `Prompt` 拆分为 `ModelRequest`（主 `SystemMessage` 与会话历史分离）。
   - 经由 `ModelInterceptor` 洋葱链进入最内层，由 `limitTools()` 收紧工具白名单，并调用 `ConversationSummarySupport.forInference()` 补充摘要证据边界。
   - 流式消费 `Flux<ChatResponse>`：
     - 先由 `separateLegacyReasoning()` 将旧版 `metadata.isThought=true` 的思考分片转为标准 `ReasoningPart`，防止内部思考混入对外正文；
     - 实时通过 `TEXT_DELTA` 向前端推送可见正文分片，同时缓存到 `pendingAssistantText`；
     - 通过 `MessageAggregator` 聚合完整响应（单轮超时上限 2 分钟）。
3. **响应校验与后置模型钩子**：
   - `requireAssistant()` 校验响应非空、未被截断（`TRUNCATED`）或安全过滤（`FILTERED`），且至少包含文本或工具调用之一。
   - `validateToolCalls()` 校验每个工具调用 ID 非空且批内唯一、`type == "function"`。
   - 逆序执行 `ModelHook.afterModel`，并以最新助手消息重新校验整批调用及工具名白名单（`requireAvailableTools`）。
4. **分支出口**：
   - **无工具调用**：逆序执行 `AgentHook.afterAgent`，返回最终回答，`finishCompleted()` 一次性提交答复、快照与 `COMPLETED` 终态。
   - **有工具调用**：先将助手调用消息落库（获得 `assistantMessageSequence` 并清空 `pendingAssistantText`），再交给 `ToolBatchExecutor.executeBatch()` 串行执行工具批次。

### 3.2 `ToolBatchExecutor` 与显式控制信号

运行时**不使用异常来驱动正常业务暂停或工作流跳转**，而是通过密封接口 [ToolBatchOutcome.java](file:///Users/xunbao/IdeaProjects/agent-root/agent/backend/runtime/src/main/java/com/dataagent/runtime/toolexecutor/ToolBatchOutcome.java) 显式返回三种控制结果：

| 控制结果 | 触发条件 | 后续行为 |
| --- | --- | --- |
| `Completed(receipts)` | 批次内全部工具执行并落库成功 | 构造完整 `ToolResponseMessage` 插入原调用消息正后方，进入下一轮模型推理 |
| `AwaitingUserInput(call, question, receipts)` | 遇到 `ask_user` 且参数解析成功 | 停止执行后续工具，保存 `PendingToolBatch` 断点并暂停当前循环 |
| `WorkflowHandoff(call, workflowName, confirmedRequest, receipts)` | 遇到 `startWorkFlow` 且参数解析成功 | 停止执行后续工具，生成“工作流已启动”与尾部 `TOOL_SKIPPED` 回执，交接给目标工作流 |

**工具异常与存储异常的隔离策略**：
- **普通工具业务异常 / `ask_user` 参数解析失败**：收敛为带 `Error:` 前缀的 `ToolResultPart(isError=true)` 正常落库并回传模型，让模型自行修正，**不中断整轮 Run**。
- **单条回执写入数据库失败**：立即通知监听器当前调用为 `RECEIPT_WRITE_FAILED`，将批次内剩余未执行调用全部通知为 `SKIPPED_BEFORE_EXECUTION`，并向上抛出存储异常终止本轮 Run。

---

## 4. 中断机制（5 类中断与处理语义）

运行时将“中断”清晰区分为以下 5 种场景，各有严格的状态落盘保证：

### 4.1 主动业务暂停（人机交互等待）
- **聊天层（`ask_user`）**：`ReactLoop.pause()` 构造 `PendingToolBatch` 写入 `AgentState`。对前端展示合并后的问题文本，但**内部快照中仍保留原始含 `toolCalls` 的 `AssistantMessage` 与前序回执**，供用户回复后无缝续跑。
- **工作流普通节点（`askHuman`）**：`WorkflowNodeContext.askHuman()` 在无答复时抛出无堆栈开销的内部控制信号 `WorkflowPausedException`，`WorkflowDriver` 捕获后直接返回原节点的等待快照（不计算下一条边）。
- **工作流 ReAct 节点（节点内 `ask_user`）**：节点 `ReactLoop.run()` 返回携带 `WorkflowReactState`（含 `PendingToolBatch` 与已耗 `modelIterationCount`）的 `ReactNodeOutcome`，由 `WorkflowNodeContext.runReact()` 抛出 `WorkflowPausedException` 交还驱动器保存。

### 4.2 迭代轮次上限（`ITERATION_LIMIT`）
- **普通聊天**：`iterate()` 耗尽 `maxModelIterations` 返回 `null`，`finishAtIterationLimit()` 落库 `ITERATION_LIMIT` 终态与已流出的 `partialMessage`，发布终态事件。
- **工作流节点**：子循环抛出 `ReactIterationLimitException`，由 `WorkflowChatRuntime.drive()` 统一捕获并调用 `finishWorkflowIncomplete()` 写入 `ITERATION_LIMIT`（保留已保存的节点草稿与之前节点快照）。

### 4.3 运行期异常中断（`FAILED`）
- `ReactLoop.chat()` 捕获 `RuntimeException` 后调用 `finishAbnormally()`：
  - 在 `finishIncomplete()` 中先临时清除线程中断标志（`Thread.interrupted()`）以确保终态与已流出的 `partialMessage` 能成功写库，结束后再恢复线程中断标志；
  - **关键保护**：失败时只写 `chat_run` 终态与可见的部分正文，**绝不覆盖 `chat_checkpoint` 中的最近成功快照**，保证下次提问仍可从一致状态继续。

### 4.4 工具范围变更拒绝恢复（`ToolScopeChangedException`）
- 若暂停期间服务端下线或修改了原批次后续待执行工具，`resumedOptions()` 会在执行任何剩余工具之前抛出 `ToolScopeChangedException`。
- 在工作流恢复场景下，`WorkflowChatRuntime` 捕获该异常后调用 `rejectWorkflowResume()`：**把原待答快照归还为等待状态（清掉本次答复）**，仅把本次恢复 Run 标记为 `FAILED`，避免用错误工具配置贸然执行产生副作用。

### 4.5 进程崩溃 / 重启冷启动中断（`INTERRUPTED`）
- 单实例服务冷启动时调用 `PostgresConversationStore.interruptActive()`：
  - 将上次进程遗留的所有活动工作流实例和 `RUNNING` 状态的 `chat_run` 统一标记为 `INTERRUPTED`（附带 `ConversationRun.RESTART_NOTE`）。
  - **绝不自动重放未完成的 Run**，避免对外部系统（Git 写入、查询等）造成不可控的重复副作用。

---

## 5. 恢复与继续（断点续跑、防重放与跨 Run 配对）

```mermaid
sequenceDiagram
    participant U as 用户
    participant Store as PostgresConversationStore
    participant RL as ReactLoop
    participant TBE as ToolBatchExecutor

    Note over U,TBE: Run 1 - 模型返回 toolA、ask_user、toolB
    RL->>TBE: 执行 toolA（成功并落库回执）
    RL->>TBE: 遇到 ask_user，返回 AwaitingUserInput
    RL->>Store: finishCompleted 保存 PendingToolBatch 与公开提问文本

    Note over U,TBE: Run 2 - 用户提交答复（携带 questionReply）
    U->>Store: begin 传入 answer 与 questionReply
    Store->>Store: 校验 questionReply 匹配与 verifyToolBatch
    Store->>Store: closeClaimedQuestion 覆盖落库旧断点（防失败重用）
    Store-->>RL: 返回内存中的原始 PendingToolBatch
    RL->>RL: resume 跳过 toolA，校验 toolB 仍在 allowedToolNames
    RL->>Store: appendTool 将用户回答作为 ask_user 回执落库（标 TOOL_ORIGIN_RUN=Run1）
    RL->>TBE: 仅执行剩余后缀 toolB
    RL->>RL: 拼齐 toolA、ask_user、toolB 完整 ToolResponseMessage，继续下一轮推理
```

### 5.1 为什么 `begin()` 要立即 `closeClaimedQuestion`？
当普通聊天的待答问题在 Run 2 被领取时，`PostgresConversationStore.begin()` 会立刻把数据库中的旧 `chat_checkpoint` 覆写为“已关闭待答”的兜底快照（将未确认的后续工具结果标为“执行结果未确认，不自动重试”），同时在内存中返回**领取前的原始断点**给本次 `ReactLoop` 使用：
- 若 Run 2 成功完成，新的 `checkpoint` 会覆盖这份兜底快照；
- 若 Run 2 中途崩溃，旧问题不会被重新暴露成可重复回答的状态，彻底杜绝同一澄清问题被反复提交。

### 5.2 跨 Run 工具回执配对
- 模型在 Run 1 发出的工具批次中，前序工具（`toolA`）的回执写在 Run 1；用户回答（`ask_user` 回执）与后续工具（`toolB`）的回执写在 Run 2。
- 运行时通过 `PendingToolBatch` 保存 `originRunId` 与 `originAssistantMessageSequence`：
  - Run 2 写入回执时，若 `runId != originRunId`，`ReactLoop.located()` 会为回执附加属性 `runtime.toolOriginRun = originRunId`，并将 `assistantMessageSequence` 指向 Run 1 的原调用消息序号，保证前端展示与历史重建能精确配对。

### 5.3 防过期 / 错位答复
- 前端提交答复必须携带 `QuestionReply(questionId)`；
- `begin()`、普通聊天 `resume()`、工作流 `WorkflowNodeContext.requireReply()` 均通过 `PendingQuestion.accepts / matches` 校验。不匹配时抛出 `StaleQuestionReplyException`，提示刷新会话后再回复。

### 5.4 多轮对话“继续”语义
- 普通多轮继续时，`begin()` 加载最近一次 `COMPLETED` 的 `CheckpointState`，`ReactLoop` 跳过系统提示词重复初始化，直接追加新的 `UserMessage` 并延续全部历史消息与 `businessData`。

---

## 6. 工作流交接与节点步进模型

### 6.1 从聊天交接到工作流（`startWorkFlow`）
1. 当模型调用 `startWorkFlow` 时，`ReactLoop.executeBatch()` 停止执行该批次后续工具，构造“工作流已启动”回执以及尾部所有未执行工具的 `TOOL_SKIPPED` 回执（暂不单独写库）。
2. `ReactLoop.chat()` 将控制权交给 `WorkflowStarter`：
   - `PostgresConversationStore.startWorkflow()` 在**同一个数据库事务**内创建工作流实例绑定，并一并提交启动回执与 `TOOL_SKIPPED` 回执；
   - 事务成功后才向前端发布 `TOOL_COMPLETED` / `TOOL_SKIPPED` 事件，并进入 `WorkflowChatRuntime.drive()`。

### 6.2 节点级原子步进与版本隔离
- **版本绑定**：`WorkflowSnapshot` 记录 `workflowName` 与 `definitionVersion`。`WorkflowDriver.step()` 恢复时严格按 `name + version` 查找原图定义，**绝不静默切换到新版本图**。
- **单节点原子提交**：`drive()` 循环调用 `driver.step()`：
  - 节点完成且未到终点/等待点 → 调用 `advanceWorkflow()` 落盘下一节点快照与乐观锁版本号，再推进下一步；
  - 节点到达 `pendingQuestion != null` 或 `WorkflowGraph.END` → 调用 `finishWorkflow()` 在同一事务内提交工作流状态、公开回复消息、更新后的聊天快照和 Run `COMPLETED` 终态。
- **节点防串帧（`nodeVisitId`）**：每次进入节点（哪怕循环返工回到同名节点）都会生成全新的 `nodeVisitId`。`WorkflowNodeContext.runReact()` 校验 `activeReactState.nodeVisitId()` 必须与当前访问一致，防止返工时误复用上次访问的对话消息或轮次。
- **节点工具裁剪与事件过滤**：工作流节点通过 `ReactAgent.nodeRunner()` 自动剔除 `startWorkFlow` 工具（禁止嵌套启动工作流），且节点内 `ReactLoop` 仅向外透出 `TOOL_STARTED` / `TOOL_COMPLETED` / `TOOL_SKIPPED` 事件，避免节点内部中间正文污染主聊天流。

---

## 7. 快照体系与持久化设计

### 7.1 核心分离：公开聊天历史 vs 内部恢复快照

运行时严格区分两套持久化数据，互不混用：

| 维度 | 公开聊天历史（`chat_run` + `history_message`） | 内部恢复快照（`chat_checkpoint` / `workflow_instance`） |
| --- | --- | --- |
| 服务对象 | 前端对话渲染、历史回溯、审计 | 模型续跑、工具批次断点恢复、工作流节点恢复 |
| 内容特点 | 仅含公开正文、工具调用与单条回执（含耗时与错误标志）；**不含隐藏思考、不含摘要指令、不含内部断点结构** | 含完整 `AgentExecutionState(messages, pendingToolBatch)`、`businessData` 或 `WorkflowSnapshot(activeReactState, pendingQuestion, answer)` |
| 写入时机 | 用户提问、发起工具调用的助手消息、每条工具回执完成后、最终回复或异常部分正文时 | 仅在 Run 成功完成、待答领取覆写、或工作流节点边界推进/完成时 |
| 一致性读取 | `snapshot()` 使用 `Isolation.SERIALIZABLE` 只读事务联合读取会话、Run、历史消息与公开待答问题 | 每次 `begin()` 在会话行锁保护下读取最近已提交快照 |

### 7.2 深拷贝与序列化保护
- `AgentState` 与 `WorkflowNodeContext` 在构造和导出快照时，均通过 [ConversationTranscript.java](file:///Users/xunbao/IdeaProjects/agent-root/agent/backend/runtime/src/main/java/com/dataagent/runtime/helper/ConversationTranscript.java) 的 `copyMessages()` 和 `copyValues()` 做深拷贝：
  - 不使用 Spring AI 2.1.0 的 `Prompt.copy()`（因其会将 `ToolResultPart` 降级为纯文本并丢失 `isError` 等字段）；
  - 对 `MediaPart` 中的 `byte[]` 及嵌套的 `Map`/`List` 做独立复制，确保运行期改动与已读快照彻底隔离。

### 7.3 全生命周期持久化时机总览

| 阶段 | 写入表 / 操作 | 事务属性 |
| --- | --- | --- |
| 受理提问 / 恢复领取 | `chat_session`(锁/建/touch) + `chat_run`(建 `RUNNING`) + `history_message`(写用户消息) + 可选 `chat_checkpoint`(关旧待答) / `workflow_instance`(claim) | 单个短事务，提交后才启异步线程 |
| 模型发出工具请求 | `history_message`(写含 `toolCalls` 的助手消息) | 独立短事务（先校验锁活动 Run） |
| 单个工具执行完成 | `history_message`(写单条工具回执与耗时) | 独立短事务（每完成一条立刻落盘） |
| 工作流交接启动 | `workflow_instance`(建实例) + `history_message`(写启动与跳过回执) | 同一短事务 |
| 工作流推进下一节点 | `workflow_instance`(更新节点快照与版本) + 可选 `history_message`(补写人工答复回执) | 同一短事务 |
| 正常完成 / 暂停提交 | `history_message`(写公开答复/提问) + `chat_checkpoint`(写新快照) + 可选 `workflow_instance`(finish) + `chat_run`(`COMPLETED`) | 同一短事务 |
| 失败 / 迭代超限 | 可选 `history_message`(写 `partialContent=true` 正文) + `workflow_instance`(finishIncomplete) + `chat_run`(`FAILED`/`ITERATION_LIMIT`) | 同一短事务（不覆写 `chat_checkpoint`） |
| 冷启动恢复 | `workflow_instance` + `chat_run` 批量标为 `INTERRUPTED` | 启动短事务 |

---

## 8. 扩展机制与上下文治理

### 8.1 Hook 生命周期（读写持久化工作状态）
- 统一按 `Hook.getOrder()` 排序：**`before*` 正序执行，`after*` 逆序执行**。
- `AgentHook`：一次 Agent 运行入口（`beforeAgent`）与正常出口（`afterAgent`）各执行一次。
- `ModelHook`：每轮模型调用前（`beforeModel`）与助手回复写入 `AgentState` 后（`afterModel`）执行。

### 8.2 上下文摘要压缩（`SummarizationHook`）
当工作消息条数超过 `recentMessagesToKeep` 且 `ConversationSummarySupport.estimateTokens()`（含消息文本、工具调用参数、回执及工具定义 Schema）达到阈值时触发：
1. **保护边界**：主系统提示词、最新用户问题永远不被压缩；若保留窗口起点落在 `ToolResponseMessage` 上，自动向前退回以保留整批工具调用与回执的完整性。
2. **结构化增量事实表**：使用独立摘要模型把新增历史提炼为扁平 JSON 键值事实表，并与旧摘要中的已有事实合并（兼容旧版自由文本摘要）。
3. **防负优化与降级**：若压缩后 token 数不降反升，或摘要模型调用失败/截断/格式非法，直接放弃替换、沿用原历史。
4. **证据边界声明**：实际发往推理模型前，`ConversationSummarySupport.forInference()` 会在摘要消息后临时插入系统说明，约束模型“缺少执行依据的历史问题只答当前记录无法确认，不编造或断言从未发生”。

### 8.3 Interceptor 洋葱链与工具安全边界
- `InterceptorChain` 将 `ModelInterceptor` 与 `ToolInterceptor` 按注册顺序由外向内包裹。
- **临时增强不污染状态**：如 `SkillCatalogInterceptor` 仅在当前请求包含 `read_skill` 时，向本次 `ModelRequest` 的系统提示词动态注入技能目录 JSON，不回写 `AgentState`。
- **工具权限防越权（`limitTools` + `MODEL_REQUEST_ID`）**：
  - `ReactAgent` 构造时禁止在模型默认选项或供应商 `extraBody` / `hostedTools` 中私自声明工具；
  - `ReactLoop.limitTools()` 确保拦截器只能从 Agent 已声明的工具集合中做子集筛选，不能注入未声明工具或篡改 `AGENT_NAME` / `SESSION_ID` 上下文；
  - 多路或重试型 `ModelInterceptor` 场景下，通过每个 chunk 上的 `runtime.modelRequestId` 反查真正产出该响应的 `ModelRequest`，确保最终执行的工具批次严格受限于实际采纳响应对应的工具范围。
