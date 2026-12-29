# 核心运行态类组装与命名简化设计

## 1. 背景与目标

### 1.1 背景

项目近期已完成两轮代码简化，但 `runtime` 与 `model` 核心执行链路中仍存在两类影响可读性的问题：

1. **组装与嵌套不合理**：
   - `RunExecution` 打包了 6 个对象（`RunContext`、`RunState`、`RunWorkflowTrack`、`RunPersistence`、`RunEventPublisher`、`initialChatState`），调用方却需要反复拆出 `context` 和 `state` 再原样传回 `persistence` 与 `events`。
   - `AgentState.businessData` 在普通聊天生产代码中从未读写，仅用于工作流节点间传递变量；但 `WorkflowSnapshot` 仍将工作流共享数据藏在 `AgentState nodeState` 内，导致 Action/Human 节点也要经由 `WorkflowNodeContext -> WorkflowSnapshot -> AgentState -> businessData` 多层穿透，并为非 Agent 节点构造和深拷贝空的 `AgentState`。
   - `WorkflowNodeContext` 直接持有整个 `RunExecution`，实际只读取其中的 `toolContext`。
   - `PendingToolBatch` 平铺了 `originRunId` 和 `originAssistantMessageSequence`，与 `ToolBatchOrigin` 重复表达同一概念。
2. **类与字段命名不够直白**：
   - `RunState` 与 `AgentState` 仅看名字无法分辨“单次请求的实时输出进度”与“可跨请求恢复的单个 Agent 推理状态”。
   - `RunState.modelIteration` 与 `AgentState.agentIteration`、`RunState.batchStop` 与 `AgentState.stopCode` 容易混淆。
   - `WorkflowSnapshot` 中的 `directQuestion`、`activeAgentName`、`nodeState`、`answer` 需要结合注释和源码才能理解其互斥关系与来源。

### 1.2 目标

- 拆平核心链路中无意义的嵌套和“拆包再回传”调用。
- 让 `Run`、`Agent`、`Workflow` 三条线的类名与字段名直白表达职责，无需依赖注释猜测用途。
- 严格遵循仓库 `AGENTS.md` 规范：禁止防御性编程、禁止 `var`、禁止内部类（Builder 除外）、纯数据模型归属 `model` 模块、业务逻辑归属对应运行/持久化模块。

### 1.3 非目标（Non-goals）

- 本次不重构 `knowledge`、`ods`、`account`、`tool` 等外围业务模块。
- 不改变任何业务行为、状态机语义、异常类型或前端 SSE/REST 协议字段。
- 不修改数据库表结构，不改变 `CheckpointJsonCodec` 与 `WorkflowInstancePersistenceService` 写入数据库的 JSON key 格式。

### 1.4 反向目标（Anti-goals）

- 不把所有协作者合并成单个 300 行的“上帝类”（保持 `RunProgress`、`RunWorkflowTrack`、`RunPersistence`、`RunEventPublisher` 各自单一职责）。
- 不引入仅为“抽象而抽象”的新接口或多余包装层。

---

## 2. 约束条件

1. **数据库与存量快照兼容**：`chat_checkpoint` 和 `workflow_instance` 表结构不变；`CheckpointJsonCodec` 和 `WorkflowInstancePersistenceService` 继续使用现有 JSON key 读写，确保已有数据和既有契约测试平滑兼容。`chat_checkpoint.business_data_json` 在写入时固定写 `"{}"`，读取时忽略（不再承载聊天业务数据）。
2. **编码规范**：遵守 `AGENTS.md` 全部规则——新抽出的纯数据 record 作为独立顶层文件放在 `model` 模块对应包下，不得使用内部类或 `var`。
3. **测试全部通过**：重构完成后，后端全部单元测试与契约测试必须通过。

---

## 3. 方案对比与决策

| 方案 | 核心做法 | 权衡 |
| :--- | :--- | :--- |
| 方案 1：原地重命名 + 轻量去冗余 | 保留现有类嵌套结构，仅重命名混淆类/字段、消除 `RunPersistence` 重复传参 | 改动最小，但未根治 `WorkflowSnapshot` 强塞 `AgentState` 存工作流变量的多层穿透问题 |
| **方案 2（已选定）：拆平三处嵌套 + 语义化重命名** | 绑定 `RunPersistence`/`RunEventPublisher` 上下文并剥离 `initialChatState`；从 `AgentState` 剥离 `businessData`；拍平 `WorkflowSnapshot` 并聚合 `PausedAgentNode`；`PendingToolBatch` 组合 `ToolBatchOrigin` | 改动集中在 `runtime`、`model` 及对应编解码与测试，规模适中，同时根治嵌套穿透与命名模糊 |
| 方案 3：激进合并为单一 `ActiveRun` | 删除 `RunState`/`RunWorkflowTrack`/`RunPersistence`/`RunEventPublisher`，合并为一个大类 | 零嵌套但单类膨胀至约 300 行，职责混杂，与近期拆出 `RunWorkflowTrack` 的演进方向相反 |

**最终选择方案 2**：在“消除无意义嵌套”和“保持职责清晰分离”之间取得最佳平衡。

---

## 4. 详细设计

### 4.1 命名对照总览

| 原类名 / 字段 | 新类名 / 字段 | 所在模块与包 | 业务含义 |
| :--- | :--- | :--- | :--- |
| `RunState` | `RunProgress` | `runtime` (`com.dataagent.runtime.agent`) | 本次 Run 的实时推进进度（消息序号、模型总调用数、流式缓存、批中止信号） |
| `RunState.nextSequence` | `RunProgress.nextMessageSequence` | 同上 | 本次 Run 下一条公开消息的写入序号 |
| `RunState.modelIteration` | `RunProgress.modelCallCount` | 同上 | 本次 Run 累计调用模型的总次数（含主 Agent 与工作流子 Agent） |
| `RunState.batchStop` | `RunProgress.batchStopSignal` | 同上 | 工具拦截器/执行器发出的批次中止信号，仅本次 Run 有效 |
| `RunWorkflowTrack.claimed` | `RunWorkflowTrack.claimedForResume` | `runtime` (`com.dataagent.runtime.agent`) | 受理事务领取、待本次 Run 恢复的工作流快照 |
| `RunWorkflowTrack.active` | `RunWorkflowTrack.runningSnapshot` | 同上 | 当前正在 `WorkflowRunner` 驱动中的工作流快照 |
| `RunWorkflowTrack.pendingPause` | `RunWorkflowTrack.pendingPauseCommit` | 同上 | 工作流暂停后等待随终态同一事务提交的暂停变更 |
| `AgentState` | `AgentLoopState` | `model` (`com.dataagent.model.agent`) | 单个 ReAct Agent（主聊天或工作流 Agent 节点）的推理循环与断点状态 |
| `AgentState.agentIteration` | `AgentLoopState.loopIteration` | 同上 | 当前 Agent 自身的 ReAct 循环次数（工作流节点跨待答累计，聊天新 Run 重置为 0） |
| `AgentState.businessData` | **移除** | — | 普通聊天不用；工作流共享变量移至 `WorkflowSnapshot.variables` |
| *(新增)* | `AcceptedRun` | `model` (`com.dataagent.model.agent`) | 受理事务的纯数据返回值：`RunContext` + 恢复的 `AgentLoopState` + 领取的 `WorkflowSnapshot` |
| `PendingToolBatch.originRunId` + `originAssistantMessageSequence` | `PendingToolBatch.origin` (`ToolBatchOrigin`) | `model` (`com.dataagent.model.chat`) | 原始工具调用批次的定位信息（复用 `ToolBatchOrigin`） |
| *(新增)* | `PausedAgentNode` | `model` (`com.dataagent.model.workflow`) | 工作流在 Agent 节点暂停时的现场：`agentName` + `agentState` (`AgentLoopState`) |
| `WorkflowSnapshot.nodeState` + `activeAgentName` | `WorkflowSnapshot.variables` + `WorkflowSnapshot.pausedAgent` | `model` (`com.dataagent.model.workflow`) | 工作流共享变量直接提至顶层；子 Agent 现场仅在 Agent 节点暂停时存在 |
| `WorkflowSnapshot.directQuestion` | `WorkflowSnapshot.humanQuestion` | 同上 | 人工节点（`WorkflowHumanNode`）直接向用户提出的问题 |
| `WorkflowSnapshot.answer` | `WorkflowSnapshot.pendingAnswer` | 同上 | 受理恢复时注入、等待当前节点消费的用户答复 |
| `WorkflowNodeContext.businessData()` | `WorkflowNodeContext.variables()` | `runtime` (`com.dataagent.runtime.workflow`) | 本次节点访问中可读写的共享工作流变量 |

---

### 4.2 Run 运行线重构

#### 1. 受理结果与运行时容器解耦

在 `model` 模块新增顶层 record `com.dataagent.model.agent.AcceptedRun`：

```java
public record AcceptedRun(
        RunContext context,
        AgentLoopState restoredChatState,
        WorkflowSnapshot claimedWorkflow) {}
```

- `PostgresConversationStore.begin(...)` 不再直接组装 `RunExecution`（也不再接收 `Consumer<AgentEvent>`），改为在短事务内完成锁账号、校验待答、登记 Run、领取等待工作流后，返回 `AcceptedRun`。
- `ChatService.stream(...)` 拿到 `AcceptedRun` 后，在后台线程调用 `ChatRuntime.run(acceptedRun, userInput, reply, eventSink::tryEmitNext)`（`ChatRuntime` 持有 `ConversationStore` 代理，或由 `ChatService` 传入）。
- `RunExecution` 不再持有 `initialChatState`，只作为单次 Run 运行期协作者的装配体：
  - `RunContext context`（不可变请求元数据）
  - `RunProgress progress`（本次 Run 实时游标与流式缓存）
  - `RunWorkflowTrack workflow`（工作流阶段追踪）
  - `RunEventPublisher events`（已绑定 `sessionId` 与 `progress`）
  - `RunPersistence persistence`（已绑定 `store`、`context` 与 `progress`）

#### 2. 消除 `RunPersistence` 与 `RunEventPublisher` 的拆包回传

- **`RunPersistence`** 构造参数改为 `(ConversationStore store, RunContext context, RunProgress progress)`：
  - `appendAssistant(AssistantMessage message)`
  - `appendTool(ToolBatchOrigin origin, ToolResultPart receipt, long durationMs)`
  - `finishCompleted(AgentLoopState chatState, AssistantMessage visible, WorkflowPauseCommit workflowPause)`
  - `rejectWorkflowResume(WorkflowSnapshot workflow, String note)`
  - `finishIncomplete(ConversationRunStatus status, String note)`
  - 调用方直接写 `runExecution.persistence().appendAssistant(persisted)`，不再先拆 `context` 和 `runState` 再传参。
- **`RunEventPublisher`** 构造参数改为 `(String sessionId, RunProgress progress, Consumer<AgentEvent> events)`：
  - `started()`、`modelStarted()`、`reasoningDelta(String text)`、`textDelta(String text)`、`modelCompleted(String text)`、`complete(String text, PendingQuestion question, String pendingToolCallId)`、`iterationLimit()`、`error(String note)` 均从内部 `progress.modelCallCount()` 读取当前模型轮次。
  - `toolStarted(int callModelIteration, ToolCall call)` 与 `toolCommitted(int callModelIteration, ToolCall call, ToolResultPart receipt, Long durationMs)` 保留显式 `callModelIteration` 参数，因为工作流工具执行期间会推进 `progress.modelCallCount()`，工具完成事件需要对应发起调用时的轮次。

#### 3. `RunProgress`（原 `RunState`）

- 方法与字段名保持直观：
  - `nextMessageSequence()` / `advanceMessageSequence()`
  - `modelCallCount()` / `nextModelCall()`
  - `batchStopSignal()` / `stopBatch(BatchStopSignal signal)` / `rootToolsDisabled()`
  - `appendPartialReasoning(String text)` / `appendPartialText(String text)` / `clearPartialOutput()` / `partialAssistantMessage()`

---

### 4.3 Agent 状态线重构

#### 1. `AgentLoopState`（原 `AgentState`）

位于 `com.dataagent.model.agent.AgentLoopState`，只保留单个 ReAct 循环真正需要的状态：

- `private List<Message> messages`（`messages()`、`appendMessage(...)`、`replaceMessages(...)`、`lastAssistant()`、`insertToolResponse(...)`）
- `private PendingToolBatch pendingToolBatch`
- `private int loopIteration`（原 `agentIteration`）
- `private String stopCode`
- `pendingQuestion()` 便捷方法保持不变。

彻底移除 `businessData` 字段及相关构造方法。

#### 2. `PendingToolBatch` 组合 `ToolBatchOrigin`

位于 `com.dataagent.model.chat.PendingToolBatch`：

```java
public record PendingToolBatch(
        PendingQuestion pendingQuestion,
        List<ToolResultPart> completedReceipts,
        List<String> allowedToolNames,
        ToolBatchOrigin origin,
        String workflowInstanceId)
```

- 构造器提供不含 `fromWorkflowInstanceId` 的 4 参重载（普通 `ask_user` 暂停时 `workflowInstanceId = null`）。
- `ToolBatchOrigin` 保留两个直观字段：`runId`、`assistantMessageSequence`（或保留原名 `originRunId`/`originAssistantMessageSequence` 由实现阶段保持全链路一致，优先改为简洁无重复前缀的 `runId` 与 `assistantMessageSequence`）。
- `withOriginSequence(int assistantMessageSequence)` 内部更新 `origin`。

---

### 4.4 Workflow 快照与节点上下文重构

#### 1. 新增顶层 record `PausedAgentNode`

位于 `com.dataagent.model.workflow.PausedAgentNode`：

```java
public record PausedAgentNode(String agentName, AgentLoopState agentState) {}
```

#### 2. 拍平 `WorkflowSnapshot`

位于 `com.dataagent.model.workflow.WorkflowSnapshot`：

```java
public record WorkflowSnapshot(
        String instanceId,
        long instanceVersion,
        String workflowName,
        int definitionVersion,
        String nodeId,
        String nodeVisitId,
        Map<String, Object> variables,
        PausedAgentNode pausedAgent,
        @With PendingQuestion humanQuestion,
        @With UserAnswer pendingAnswer)
```

- `start(workflowName, definitionVersion, firstNodeId, variables)`：创建 `new LinkedHashMap<>(variables)`，`pausedAgent = null`，`humanQuestion = null`，`pendingAnswer = null`。
- `nextNode(nextId, updatedVariables)`：创建新的 `nodeVisitId` 和 `new LinkedHashMap<>(updatedVariables)`，清空 `pausedAgent`、`humanQuestion`、`pendingAnswer`。
- `withPausedAgent(String agentName, AgentLoopState agentState, Map<String, Object> updatedVariables)`：保存暂停中的子 Agent 现场与更新后的 `variables`，清空 `humanQuestion` 和 `pendingAnswer`。
- `withHumanQuestion(PendingQuestion question, Map<String, Object> updatedVariables)`：保存人工节点提问与更新后的 `variables`，清空 `pausedAgent` 和 `pendingAnswer`。
- `pendingQuestion()`：`return pausedAgent != null ? pausedAgent.agentState().pendingQuestion() : humanQuestion;`

#### 3. 简化 `WorkflowNodeContext`

位于 `com.dataagent.runtime.workflow.WorkflowNodeContext`：

- 构造参数为 `(WorkflowSnapshot snapshot, Map<String, Object> toolContext)`，**不再持有 `RunExecution`**。
- 构造时只深拷贝 `ConversationTranscript.copyValues(snapshot.variables())` 作为本次节点访问的独立 `variables` Map；不再为非 Agent 节点复制 `AgentLoopState`。
- `WorkflowGraph.stepAgent(...)` 中：
  - 首次进入节点（`snapshot.pausedAgent() == null`）：新建 `new AgentLoopState(List.of(new SystemMessage(...), new UserMessage(instruction)))` 执行。
  - 恢复进入节点（`snapshot.pausedAgent() != null`）：校验 `agentName` 匹配后，深拷贝 `ConversationTranscript.copyState(snapshot.pausedAgent().agentState())` 继续执行。
  - 若节点暂停（`state.getPendingToolBatch() != null`）：返回 `snapshot.withPausedAgent(agent.agentName(), state, context.variables())`。
  - 若节点因 `stopCode` 退出：`context.markStopped(state.getStopCode())` 供后续条件边使用，随后 `snapshot.nextNode(nextId, context.variables())`。

---

### 4.5 持久化编解码适配（保持存储兼容）

- **`ChatCheckpointPersistenceService`**：
  - `put(...)` 接收 `AgentLoopState`，`businessDataJson` 固定写入 `"{}"`。
  - `decode(...)` 返回 `AgentLoopState`，不再读取 `businessDataJson`。
- **`WorkflowInstancePersistenceService`**：
  - `encodeSnapshot(WorkflowSnapshot)`：
    - `"data"` 直接取 `snapshot.variables()`。
    - `"activeReact"` 在 `snapshot.pausedAgent() != null` 时编码 `agentName`、`iterations`（`loopIteration`）、`messages`、`pendingBatch`。
    - `"directQuestion"` 在 `snapshot.pausedAgent() == null && snapshot.humanQuestion() != null` 时编码 `humanQuestion`。
    - `"answer"` 编码 `snapshot.pendingAnswer()`。
  - `decodeSnapshot(...)`：
    - `"data"` 直接还原为 `Map<String, Object> variables`。
    - `"activeReact"` 非空时才构造 `AgentLoopState` 并包装为 `PausedAgentNode`；为空时 `pausedAgent = null`，不再构造空 `AgentLoopState`。
- **`CheckpointJsonCodec`**：
  - `encodePendingBatch` / `restorePendingBatch` 适配 `PendingToolBatch.origin()`，JSON key 保持 `"originRunId"`、`"originAssistantSequence"` 等原样不变。

---

## 5. 留给实现阶段的细节

- `ChatRuntime` 如何拿到 `ConversationStore`（直接由 `ChatService` 传入 `transactionalStore` 还是在 `ChatRuntime` 注入 `ConversationStore`）以现有 Spring Bean 依赖不引入循环依赖为准。
- 全部受影响的测试类（`RunStateTest`、`RunPersistenceTest`、`ChatRuntimeTest`、`WorkflowSnapshotTest`、`WorkflowNodeContextTest`、`ConversationTranscriptStateTest`、`PendingToolBatchCodecTest`、`DbtModelingWorkflowTest`、`PersistenceNamingIntegrationTest` 等）同步更新名称与断言；`RunStateTest` 重命名为 `RunProgressTest`。
- 检查 `Hook`、`ModelInterceptor`、`ToolInterceptor` 及其实现类的参数类型从 `AgentState` 同步替换为 `AgentLoopState`。
