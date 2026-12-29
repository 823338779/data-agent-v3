# 核心运行态类组装与命名简化 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 拆平 `runtime` 与 `model` 核心执行链路中的冗余嵌套与“拆包回传”，并以直白的业务命名统一 Run、Agent、Workflow 三条状态线。

**Architecture:** 按依赖自底向上分 4 个可独立编译验证的任务推进：先用 `ToolBatchOrigin` 收敛 `PendingToolBatch`；再将 `AgentState` 重构为不含 `businessData` 的 `AgentLoopState` 并拍平 `WorkflowSnapshot`/`WorkflowNodeContext`；接着将 `RunState` 重构为 `RunProgress` 并让 `RunPersistence`/`RunEventPublisher` 绑定上下文消除重复传参；最后抽出 `AcceptedRun` 解耦受理事务与 `RunExecution` 装配。

**Tech Stack:** Java 17, Spring Boot 4.2, Spring AI 2.1, Fastjson2, MyBatis-Plus, Maven (`backend/pom.xml`), JUnit 5

**Spec:** `docs/superpowers/specs/2026-12-29-runtime-state-simplification-design.md`

## Global Constraints

- 严格遵守 `AGENTS.md`：禁止防御性编程、直白表达业务目的和逻辑、禁止使用 `var`、禁止内部类（Builder 除外）。
- 纯数据无业务逻辑的新类型（`AcceptedRun`、`PausedAgentNode`、`AgentLoopState` 等）必须作为独立顶层文件放在 `model` 模块对应业务包下；有业务逻辑的类放在 `runtime`/`persistence`/`app` 对应包下。
- 数据库表结构与 `CheckpointJsonCodec`、`WorkflowInstancePersistenceService` 写入的 JSON key 保持不变（`chat_checkpoint.business_data_json` 固定写 `"{}"`，读取时忽略；工作流快照 JSON 保持 `"data"`、`"activeReact"`、`"directQuestion"`、`"answer"`；批次 JSON 保持 `"originRunId"`、`"originAssistantSequence"`）。
- 不改变任何对外 HTTP/SSE 协议字段、状态机语义或异常类型。

## Review Focus

1. `PendingToolBatch` 经 `CheckpointJsonCodec` 编解码与 `withOriginSequence(...)` 往返后，`origin.runId()` / `origin.assistantMessageSequence()` 与既有 JSON key `"originRunId"` / `"originAssistantSequence"` 完全对齐（由 Task 1 测试钉住）。
2. 非 Agent 节点（Action / Human）对应的 `WorkflowSnapshot` 中 `pausedAgent == null`；修改 `WorkflowNodeContext.variables()` 不污染原快照，且经 `WorkflowInstancePersistenceService` 编解码往返后 `pausedAgent` 仍为 `null`、`variables` 与 `humanQuestion` 完整保留（由 Task 2 测试钉住）。
3. 存量 `chat_checkpoint` 的 `business_data_json` 为非空 JSON 或 `"{}"` 时，`ChatCheckpointPersistenceService.decode(...)` 正常返回 `AgentLoopState` 且再次 `put(...)` 固定写入 `"{}"`（由 Task 2 测试钉住）。
4. 工作流工具内部多次调用模型推进 `RunProgress.modelCallCount()` 后，主 Agent 的 `toolCommitted` 事件仍上报发起该工具调用时的 `callModelIteration`（由 Task 3 测试钉住）。
5. 通过 `AcceptedRun` 驱动新会话（`restoredChatState == null`）以及工作流恢复失败（`claimedWorkflow != null` 且触发 `ToolScopeChangedException` 归还待答）时，`ChatRuntime` 正确装配 `RunExecution` 并完成提交或归还（由 Task 4 测试钉住）。

---

### Task 1: 统一 `PendingToolBatch` 与 `ToolBatchOrigin`

**Files:**
- Modify: `backend/model/src/main/java/com/dataagent/model/tool/ToolBatchOrigin.java`
- Modify: `backend/model/src/main/java/com/dataagent/model/chat/PendingToolBatch.java`
- Modify: `backend/persistence/src/main/java/com/dataagent/persistence/service/CheckpointJsonCodec.java`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/agent/RunPersistence.java`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/helper/ConversationTranscript.java`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/toolexecutor/ToolBatchExecutor.java`
- Modify: `backend/app/src/main/java/com/dataagent/app/PostgresConversationStore.java`
- Test: `backend/model/src/test/java/com/dataagent/model/chat/PendingToolBatchTest.java`
- Test: `backend/model/src/test/java/com/dataagent/model/workflow/WorkflowSnapshotTest.java`
- Test: `backend/persistence/src/test/java/com/dataagent/persistence/service/PendingToolBatchCodecTest.java`
- Test: `backend/runtime/src/test/java/com/dataagent/runtime/agent/RunPersistenceTest.java`
- Test: `backend/runtime/src/test/java/com/dataagent/runtime/helper/ConversationTranscriptStateTest.java`
- Test: `backend/app/src/test/java/com/dataagent/app/persistence/PersistenceNamingIntegrationTest.java`

**Interfaces:**
- Produces:
  - `com.dataagent.model.tool.ToolBatchOrigin(String runId, int assistantMessageSequence)`
  - `com.dataagent.model.chat.PendingToolBatch(PendingQuestion pendingQuestion, List<ToolResultPart> completedReceipts, List<String> allowedToolNames, ToolBatchOrigin origin, String workflowInstanceId)`
  - 4 参重载构造器 `PendingToolBatch(PendingQuestion, List<ToolResultPart>, List<String>, ToolBatchOrigin)`（`workflowInstanceId = null`）
  - `PendingToolBatch.origin()`、`PendingToolBatch.withOriginSequence(int assistantMessageSequence)`、`PendingToolBatch.withWorkflowQuestion(PendingQuestion updatedQuestion)`

- [ ] **Step 1: 更新 `PendingToolBatchTest` 与 `PendingToolBatchCodecTest` 为组合 `ToolBatchOrigin` 的断言**

在 `PendingToolBatchTest.java` 和 `PendingToolBatchCodecTest.java` 中将 `PendingToolBatch` 构造改为传入 `new ToolBatchOrigin("run-1", 2)`，新增/更新断言验证：
- `batch.origin().runId()` 为 `"run-1"`，`batch.origin().assistantMessageSequence()` 为 `2`
- `batch.withOriginSequence(5).origin()` 等于 `new ToolBatchOrigin("run-1", 5)`
- `CheckpointJsonCodec.encodePendingBatch(batch)` 输出 JSON 仍包含 `"originRunId": "run-1"` 与 `"originAssistantSequence": 2`，反序列化后 `origin()` 与原值相等。

- [ ] **Step 2: 运行测试确认当前失败**

Run: `mvn -f backend/pom.xml -pl model,persistence -Dtest=PendingToolBatchTest,PendingToolBatchCodecTest test`
Expected: FAIL（编译失败，`PendingToolBatch` 尚未接受 `ToolBatchOrigin`）。

- [ ] **Step 3: 重构 `ToolBatchOrigin`、`PendingToolBatch` 及全部调用方**

- `ToolBatchOrigin.java`：字段改为 `(String runId, int assistantMessageSequence)`。
- `PendingToolBatch.java`：用 `ToolBatchOrigin origin` 替换 `originRunId` 和 `originAssistantMessageSequence`，保留 4 参重载构造器、`isWorkflowPause()`、`verifyAgainst(...)`、`withOriginSequence(int)`、`withWorkflowQuestion(PendingQuestion)`。
- 同步更新 `CheckpointJsonCodec`（继续读写 `"originRunId"` 和 `"originAssistantSequence"`）、`RunPersistence`、`ConversationTranscript`、`ToolBatchExecutor`、`PostgresConversationStore` 以及所有测试中的 `PendingToolBatch` / `ToolBatchOrigin` 构造和访问点。

- [ ] **Step 4: 运行全模块编译与受影响测试**

Run: `mvn -f backend/pom.xml -pl model,persistence,runtime test && mvn -f backend/pom.xml -pl app test-compile`
Expected: PASS（0 errors, 0 failures）。

- [ ] **Step 5: 提交 Task 1**

```bash
git add -A
git commit -m "refactor: compose ToolBatchOrigin in PendingToolBatch"
```

---

### Task 2: 重构 `AgentState` → `AgentLoopState`（移除 `businessData`）并拍平 `WorkflowSnapshot` / `WorkflowNodeContext`

**Files:**
- Create: `backend/model/src/main/java/com/dataagent/model/agent/AgentLoopState.java`
- Delete: `backend/model/src/main/java/com/dataagent/model/agent/AgentState.java`
- Create: `backend/model/src/main/java/com/dataagent/model/workflow/PausedAgentNode.java`
- Modify: `backend/model/src/main/java/com/dataagent/model/workflow/WorkflowSnapshot.java`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/workflow/WorkflowNodeContext.java`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/workflow/WorkflowGraph.java`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/workflow/WorkflowRunner.java`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/helper/ConversationTranscript.java`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/agent/ChatRuntime.java`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/agent/ReactAgent.java`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/agent/RunExecution.java`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/agent/RunPersistence.java`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/agent/ModelStreamCaller.java`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/persistence/ConversationStore.java`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/hook/Hook.java`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/hook/AgentHooks.java`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/hookImpl/ConversationSummarizerHook.java`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/hookImpl/MemoryTagsHook.java`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/interceptor/ModelInterceptor.java`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/interceptor/ToolInterceptor.java`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/interceptorImpl/OdsContextInterceptor.java`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/interceptorImpl/SkillCatalogInterceptor.java`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/toolexecutor/ToolExecutor.java`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/toolexecutor/ToolBatchExecutor.java`
- Modify: `backend/persistence/src/main/java/com/dataagent/persistence/service/CheckpointJsonCodec.java`
- Modify: `backend/persistence/src/main/java/com/dataagent/persistence/service/ChatCheckpointPersistenceService.java`
- Modify: `backend/persistence/src/main/java/com/dataagent/persistence/service/WorkflowInstancePersistenceService.java`
- Modify: `backend/app/src/main/java/com/dataagent/app/PostgresConversationStore.java`
- Modify: `backend/app/src/main/java/com/dataagent/app/workflow/DbtModelingWorkflow.java`
- Modify: `backend/app/src/main/java/com/dataagent/app/workflow/DbtOdsStopInterceptor.java`
- Test: `backend/model/src/test/java/com/dataagent/model/workflow/WorkflowSnapshotTest.java`
- Test: `backend/persistence/src/test/java/com/dataagent/persistence/service/PendingToolBatchCodecTest.java`
- Test: `backend/persistence/src/test/java/com/dataagent/persistence/service/ChatCheckpointPersistenceContractTest.java`
- Test: `backend/runtime/src/test/java/com/dataagent/runtime/workflow/WorkflowNodeContextTest.java`
- Test: `backend/runtime/src/test/java/com/dataagent/runtime/helper/ConversationTranscriptStateTest.java`
- Test: `backend/runtime/src/test/java/com/dataagent/runtime/agent/ChatRuntimeTest.java`
- Test: `backend/runtime/src/test/java/com/dataagent/runtime/agent/AgentExtensionsTest.java`
- Test: `backend/runtime/src/test/java/com/dataagent/runtime/agent/RecordingConversationStore.java`
- Test: `backend/runtime/src/test/java/com/dataagent/runtime/agent/RecordingHook.java`
- Test: `backend/runtime/src/test/java/com/dataagent/runtime/agent/RunPersistenceTest.java`
- Test: `backend/runtime/src/test/java/com/dataagent/runtime/prompt/AgentPromptTest.java`
- Test: `backend/runtime/src/test/java/com/dataagent/runtime/prompt/ConversationSummarizerTest.java`
- Test: `backend/app/src/test/java/com/dataagent/app/workflow/DbtModelingWorkflowTest.java`
- Test: `backend/app/src/test/java/com/dataagent/app/workflow/DbtOdsStopInterceptorTest.java`
- Test: `backend/app/src/test/java/com/dataagent/app/workflow/WorkflowTestConversationStore.java`
- Test: `backend/app/src/test/java/com/dataagent/app/config/*ToolScopeTest.java`
- Test: `backend/app/src/test/java/com/dataagent/app/sandbox/SandboxServiceTest.java`
- Test: `backend/app/src/test/java/com/dataagent/app/persistence/PersistenceNamingIntegrationTest.java`

**Interfaces:**
- Consumes: Task 1 的 `PendingToolBatch(PendingQuestion, List<ToolResultPart>, List<String>, ToolBatchOrigin, String)`
- Produces:
  - `com.dataagent.model.agent.AgentLoopState`：构造器 `AgentLoopState(List<Message> messages)`；方法 `messages()`、`appendMessage(Message)`、`replaceMessages(List<Message>)`、`lastAssistant()`、`insertToolResponse(ToolResponseMessage)`、`pendingQuestion()`；字段 getter/setter `pendingToolBatch`、`loopIteration`、`stopCode`（无 `businessData`）
  - `com.dataagent.model.workflow.PausedAgentNode(String agentName, AgentLoopState agentState)`
  - `com.dataagent.model.workflow.WorkflowSnapshot(String instanceId, long instanceVersion, String workflowName, int definitionVersion, String nodeId, String nodeVisitId, Map<String, Object> variables, PausedAgentNode pausedAgent, @With PendingQuestion humanQuestion, @With UserAnswer pendingAnswer)`；工厂与变换方法 `start(...)`、`nextNode(String nextId, Map<String, Object> updatedVariables)`、`withVersion(long)`、`withPausedAgent(String agentName, AgentLoopState agentState, Map<String, Object> updatedVariables)`、`withHumanQuestion(PendingQuestion question, Map<String, Object> updatedVariables)`、`pendingQuestion()`
  - `com.dataagent.runtime.workflow.WorkflowNodeContext(WorkflowSnapshot snapshot, Map<String, Object> toolContext)`；方法 `variables()`、`toolContext()`、`stopCode()`、`isStopped()`、`markStopped(String)`、`renderInstruction(String)`

- [ ] **Step 1: 更新 `WorkflowSnapshotTest`、`WorkflowNodeContextTest` 与 `ChatCheckpointPersistenceContractTest` 覆盖新结构与 Review Focus #2/#3**

- `WorkflowSnapshotTest`：
  - 验证 `WorkflowSnapshot.start(...)` 后 `pausedAgent() == null`、`humanQuestion() == null`、`variables()` 包含初始数据。
  - 验证 `withHumanQuestion(...)` 后 `pausedAgent() == null` 且 `pendingQuestion()` 返回 `humanQuestion`。
  - 验证 `withPausedAgent(...)` 后 `humanQuestion() == null` 且 `pendingQuestion()` 返回 `pausedAgent().agentState().pendingQuestion()`。
- `WorkflowNodeContextTest`：
  - 验证修改 `context.variables()` 不会污染原 `WorkflowSnapshot.variables()`（深拷贝隔离），且 `WorkflowNodeContext` 构造只需要 `(snapshot, toolContext)` 不依赖 `RunExecution`。
- `ChatCheckpointPersistenceContractTest` / `PendingToolBatchCodecTest`：
  - 验证 `ChatCheckpointPersistenceService.decode(...)` 对存量非空 `business_data_json` 正常解码出 `AgentLoopState`，再次 `put(...)` 时 `business_data_json` 固定写入 `"{}"`。
  - 验证 `WorkflowInstancePersistenceService.encodeSnapshot/decodeSnapshot` 对 Human 节点往返后 `pausedAgent() == null`、`variables()` 与 `humanQuestion()` 完整保留；对 Agent 节点往返后 `pausedAgent()` 还原 `agentName`、`loopIteration`、`messages`、`pendingToolBatch`。

- [ ] **Step 2: 运行测试确认当前失败**

Run: `mvn -f backend/pom.xml -pl model,persistence,runtime -Dtest=WorkflowSnapshotTest,WorkflowNodeContextTest,PendingToolBatchCodecTest test`
Expected: FAIL（`AgentLoopState`、`PausedAgentNode` 与新 `WorkflowSnapshot` 尚未定义）。

- [ ] **Step 3: 创建 `AgentLoopState`、`PausedAgentNode` 并重构 `WorkflowSnapshot` 与 `WorkflowNodeContext`**

- 新建 `AgentLoopState.java`（删除 `AgentState.java`）：保留 `messages`、`pendingToolBatch`、`loopIteration`、`stopCode`，移除 `businessData`。
- 新建 `PausedAgentNode.java`：`public record PausedAgentNode(String agentName, AgentLoopState agentState) {}`。
- 更新 `WorkflowSnapshot.java`：按接口签名拍平顶层字段，提供 `start`、`nextNode`、`withVersion`、`withPausedAgent`、`withHumanQuestion`、`pendingQuestion`。
- 更新 `WorkflowNodeContext.java`：只持有 `(WorkflowSnapshot snapshot, Map<String, Object> toolContext)`，构造时仅深拷贝 `ConversationTranscript.copyValues(snapshot.variables())`。

- [ ] **Step 4: 更新 `runtime`、`persistence`、`app` 全部引用与测试**

- `WorkflowGraph.java`：`step(...)` 构造 `new WorkflowNodeContext(snapshot, runExecution.context().toolContext())`；`stepHuman` 返回 `snapshot.withHumanQuestion(question, context.variables())`；`stepAgent` 在 `snapshot.pausedAgent() == null` 时新建 `AgentLoopState`，否则深拷贝 `snapshot.pausedAgent().agentState()`，暂停时返回 `snapshot.withPausedAgent(agent.agentName(), state, context.variables())`。
- `WorkflowRunner.java`：`next.variables().get("result")` 读取工作流结果。
- `ConversationTranscript.java`：`copyState(AgentLoopState)` / `copyChatState(AgentLoopState)` 移除 `businessData` 拷贝，重置 `loopIteration` 为 `0`。
- `ChatCheckpointPersistenceService.java`：`put(...)` 固定写入 `businessDataJson = "{}"`；`decode(...)` 直接返回 `new AgentLoopState(messages)` 并按需恢复 `pendingToolBatch`。
- `WorkflowInstancePersistenceService.java`：`encodeSnapshot`/`decodeSnapshot` 适配 `variables`、`pausedAgent`、`humanQuestion`、`pendingAnswer`，保持 JSON key `"data"`、`"activeReact"`、`"directQuestion"`、`"answer"` 不变。
- `DbtModelingWorkflow.java`、`DbtOdsStopInterceptor.java`、`PostgresConversationStore.java`、所有 `Hook`/`Interceptor` 及测试文件同步将 `AgentState` → `AgentLoopState`、`getAgentIteration/setAgentIteration` → `getLoopIteration/setLoopIteration`、`businessData()` → `variables()`。

- [ ] **Step 5: 运行全模块编译与单元测试**

Run: `mvn -f backend/pom.xml -pl model,persistence,runtime test && mvn -f backend/pom.xml -pl app -Dtest=DbtModelingWorkflowTest,DbtOdsStopInterceptorTest,WebSearchToolScopeTest,MemoryToolScopeTest,KnowledgeToolScopeTest,OdsToolScopeTest,SandboxServiceTest test`
Expected: PASS（全部通过）。

- [ ] **Step 6: 提交 Task 2**

```bash
git add -A
git commit -m "refactor: rename AgentState to AgentLoopState and flatten WorkflowSnapshot"
```

---

### Task 3: 重构 `RunState` → `RunProgress`，语义化 `RunWorkflowTrack`，并绑定 `RunPersistence` / `RunEventPublisher` 上下文

**Files:**
- Create: `backend/runtime/src/main/java/com/dataagent/runtime/agent/RunProgress.java`
- Delete: `backend/runtime/src/main/java/com/dataagent/runtime/agent/RunState.java`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/agent/RunWorkflowTrack.java`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/agent/RunPersistence.java`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/agent/RunEventPublisher.java`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/agent/RunExecution.java`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/agent/ChatRuntime.java`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/agent/ReactAgent.java`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/agent/ModelStreamCaller.java`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/toolexecutor/ToolBatchExecutor.java`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/workflow/WorkflowRunner.java`
- Create: `backend/runtime/src/test/java/com/dataagent/runtime/agent/RunProgressTest.java`
- Delete: `backend/runtime/src/test/java/com/dataagent/runtime/agent/RunStateTest.java`
- Modify: `backend/runtime/src/test/java/com/dataagent/runtime/agent/RunPersistenceTest.java`
- Modify: `backend/runtime/src/test/java/com/dataagent/runtime/agent/RunEventPublisherTest.java`
- Modify: `backend/runtime/src/test/java/com/dataagent/runtime/agent/ChatRuntimeTest.java`

**Interfaces:**
- Consumes: Task 1–2 的 `ToolBatchOrigin`、`AgentLoopState`、`WorkflowSnapshot`
- Produces:
  - `com.dataagent.runtime.agent.RunProgress`：方法 `nextMessageSequence()`、`advanceMessageSequence()`、`modelCallCount()`、`nextModelCall()`、`batchStopSignal()`、`stopBatch(BatchStopSignal)`、`rootToolsDisabled()`、`appendPartialReasoning(String)`、`appendPartialText(String)`、`clearPartialOutput()`、`partialAssistantMessage()`
  - `com.dataagent.runtime.agent.RunWorkflowTrack`：字段 `claimedForResume`、`runningSnapshot`、`pendingPauseCommit`；方法 `inWorkflow()`、`runningSnapshot()`、`claimedForResume()`、`requireClaimedForResume(String instanceId)`、`clearClaimedForResume()`、`enter(WorkflowSnapshot)`、`advance(WorkflowSnapshot)`、`exit()`、`recordPause(WorkflowPauseCommit)`、`pendingPauseCommit()`
  - `com.dataagent.runtime.agent.RunPersistence(ConversationStore store, RunContext context, RunProgress progress)`：无重复上下文参数的 `appendAssistant(AssistantMessage)`、`appendTool(ToolBatchOrigin, ToolResultPart, long)`、`finishCompleted(AgentLoopState, AssistantMessage, WorkflowPauseCommit)`、`rejectWorkflowResume(WorkflowSnapshot, String)`、`finishIncomplete(ConversationRunStatus, String)`
  - `com.dataagent.runtime.agent.RunEventPublisher(String sessionId, RunProgress progress, Consumer<AgentEvent> events)`：`started()`、`modelStarted()`、`reasoningDelta(String)`、`textDelta(String)`、`modelCompleted(String)`、`complete(String, PendingQuestion, String)`、`iterationLimit()`、`error(String)` 自动读 `progress.modelCallCount()`；`toolStarted(int callModelIteration, ToolCall)` 与 `toolCommitted(int callModelIteration, ToolCall, ToolResultPart, Long)` 保留显式 `callModelIteration`
  - `RunExecution.progress()` 替代 `RunExecution.state()`

- [ ] **Step 1: 编写/更新 `RunProgressTest`、`RunPersistenceTest`、`RunEventPublisherTest`（含 Review Focus #4）**

- `RunProgressTest`（替换 `RunStateTest`）：验证 `nextMessageSequence`、`nextModelCall`、`partialText`/`partialReasoning` 缓冲与 `clearPartialOutput()`、`batchStopSignal` 与 `rootToolsDisabled()`。
- `RunPersistenceTest`：构造 `new RunPersistence(store, context, progress)`，调用无重复参数的 `appendAssistant(message)`、`appendTool(origin, receipt, durationMs)`、`finishCompleted(...)`、`finishIncomplete(...)`，断言传给 `ConversationStore` 的序号和模型轮次正确。
- `RunEventPublisherTest`：构造 `new RunEventPublisher(sessionId, progress, events)`，验证 `progress.nextModelCall()` 推进后 `modelStarted()`/`textDelta(...)`/`complete(...)` 自动携带最新 `modelCallCount()`；并且当 `progress.nextModelCall()` 再次推进后，调用 `toolCommitted(1, call, receipt, 10L)` 仍发送 `iteration = 1`（Review Focus #4）。

- [ ] **Step 2: 运行测试确认当前失败**

Run: `mvn -f backend/pom.xml -pl runtime -Dtest=RunProgressTest,RunPersistenceTest,RunEventPublisherTest test`
Expected: FAIL（`RunProgress` 尚未存在，`RunPersistence` 与 `RunEventPublisher` 构造签名不匹配）。

- [ ] **Step 3: 实现 `RunProgress` 并重构 `RunWorkflowTrack`、`RunPersistence`、`RunEventPublisher`、`RunExecution` 及调用方**

- 新建 `RunProgress.java`（删除 `RunState.java`）。
- 更新 `RunWorkflowTrack.java` 字段与方法名。
- 更新 `RunPersistence.java` 与 `RunEventPublisher.java`，直接持有 `context`/`progress`，删除冗余参数。
- 更新 `RunExecution.java`：内部装配 `RunProgress`、`RunWorkflowTrack`、`RunEventPublisher(sessionId, progress, events)`、`RunPersistence(store, context, progress)`，暴露 `progress()` 替代 `state()`。
- 同步简化 `ChatRuntime`、`ReactAgent`、`ModelStreamCaller`、`ToolBatchExecutor`、`WorkflowRunner` 中的全部调用点。

- [ ] **Step 4: 运行 `runtime` 与 `app` 单元测试**

Run: `mvn -f backend/pom.xml -pl runtime test && mvn -f backend/pom.xml -pl app test-compile`
Expected: PASS（全部通过）。

- [ ] **Step 5: 提交 Task 3**

```bash
git add -A
git commit -m "refactor: rename RunState to RunProgress and bind RunPersistence/RunEventPublisher"
```

---

### Task 4: 新增 `AcceptedRun`，解耦 `PostgresConversationStore.begin(...)` 与 `RunExecution`

**Files:**
- Create: `backend/model/src/main/java/com/dataagent/model/agent/AcceptedRun.java`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/agent/RunExecution.java`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/agent/ChatRuntime.java`
- Modify: `backend/app/src/main/java/com/dataagent/app/PostgresConversationStore.java`
- Modify: `backend/app/src/main/java/com/dataagent/app/api/ChatService.java`
- Test: `backend/runtime/src/test/java/com/dataagent/runtime/agent/ChatRuntimeTest.java`
- Test: `backend/runtime/src/test/java/com/dataagent/runtime/agent/AgentExtensionsTest.java`
- Test: `backend/runtime/src/test/java/com/dataagent/runtime/agent/MemoryBatchTest.java`
- Test: `backend/app/src/test/java/com/dataagent/app/PostgresConversationStoreContractTest.java`
- Test: `backend/app/src/test/java/com/dataagent/app/workflow/DbtModelingWorkflowTest.java`
- Test: `backend/app/src/test/java/com/dataagent/app/persistence/PersistenceNamingIntegrationTest.java`

**Interfaces:**
- Consumes: Task 2–3 的 `RunContext`、`AgentLoopState`、`WorkflowSnapshot`、`RunProgress`、`RunWorkflowTrack`、`RunPersistence`、`RunEventPublisher`
- Produces:
  - `com.dataagent.model.agent.AcceptedRun(RunContext context, AgentLoopState restoredChatState, WorkflowSnapshot claimedWorkflow)`
  - `RunExecution(RunContext context, WorkflowSnapshot claimedWorkflow, Consumer<AgentEvent> events, ConversationStore store)`（不再持有 `initialChatState`）
  - `ChatRuntime(Optional<ReactAgent> chatAgent, WorkflowRunner workflows, ConversationStore store)`，入口 `run(AcceptedRun acceptedRun, String userInput, QuestionReply reply, Consumer<AgentEvent> events)`
  - `PostgresConversationStore.begin(...)` 移除 `Consumer<AgentEvent> events` 参数及 `ObjectProvider<ConversationStore> transactionalStore` 字段，直接返回 `AcceptedRun`

- [ ] **Step 1: 更新 `ChatRuntimeTest` 与 `PostgresConversationStoreContractTest` 适配 `AcceptedRun`（覆盖 Review Focus #5）**

- `ChatRuntimeTest`：改为构造 `new ChatRuntime(Optional.of(agent), workflows, store)` 并传入 `new AcceptedRun(context, restoredChatState, claimedWorkflow)` 与 `events::add`；确认覆盖新会话（`restoredChatState == null`）以及工作流恢复触发 `ToolScopeChangedException` 归还 `claimedWorkflow` 的用例。
- `PostgresConversationStoreContractTest`：验证 `begin(...)` 不再需要 `Consumer<AgentEvent>`，返回 `AcceptedRun`，包含正确的 `context()`、`restoredChatState()`、`claimedWorkflow()`。

- [ ] **Step 2: 运行测试确认当前失败**

Run: `mvn -f backend/pom.xml -pl runtime -Dtest=ChatRuntimeTest test`
Expected: FAIL（`AcceptedRun` 尚未存在，`ChatRuntime` 构造与 `run` 签名不匹配）。

- [ ] **Step 3: 实现 `AcceptedRun` 并解耦 `RunExecution`、`ChatRuntime`、`PostgresConversationStore`、`ChatService`**

- 新建 `backend/model/src/main/java/com/dataagent/model/agent/AcceptedRun.java`。
- `RunExecution.java`：移除 `initialChatState` 字段，构造器改为 `RunExecution(RunContext context, WorkflowSnapshot claimedWorkflow, Consumer<AgentEvent> events, ConversationStore store)`。
- `ChatRuntime.java`：注入 `ConversationStore store`（Spring 注入 `PostgresConversationStore` 事务代理，无循环依赖）；`run(AcceptedRun acceptedRun, String userInput, QuestionReply reply, Consumer<AgentEvent> events)` 内部创建 `RunExecution` 并读取 `acceptedRun.restoredChatState()`。
- `PostgresConversationStore.java`：删除 `ObjectProvider<ConversationStore> transactionalStore` 字段；`begin(...)` 移除 `Consumer<AgentEvent> events` 参数，返回 `new AcceptedRun(new RunContext(identity, sessionId, runId, Map.copyOf(turn)), state, claimed)`。
- `ChatService.java`：短事务内调用 `conversationStore.begin(...)` 得到 `AcceptedRun`，后台线程调用 `runtime.run(acceptedRun, message, request.getQuestionReply(), eventSink::tryEmitNext)`。
- 同步更新其余测试类（`AgentExtensionsTest`、`MemoryBatchTest`、`DbtModelingWorkflowTest`、`PersistenceNamingIntegrationTest`）。

- [ ] **Step 4: 运行全后端编译与测试验证**

Run: `mvn -f backend/pom.xml -pl model,sandbox,tool,runtime,persistence test`
And: `mvn -f backend/pom.xml -pl app -Dtest=DbtModelingWorkflowTest,DbtOdsStopInterceptorTest,WebSearchToolScopeTest,MemoryToolScopeTest,KnowledgeToolScopeTest,OdsToolScopeTest,SandboxServiceTest test`
Expected: PASS（全部通过；若本地 Docker 可用可一并运行 `PostgresConversationStoreContractTest` 与 `PersistenceNamingIntegrationTest`）。

- [ ] **Step 5: 提交 Task 4**

```bash
git add -A
git commit -m "refactor: extract AcceptedRun to decouple conversation acceptance from RunExecution"
```
