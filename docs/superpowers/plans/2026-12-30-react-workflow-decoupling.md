# ReAct 与 Workflow 平级解耦 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 将 ReAct 对话引擎与 Workflow 图引擎从双层套娃重构为单运行时（`ChatRuntime`）平级调度，端到端统一外部用户答复生命周期，并落地“中断即截断批次、尾部补跳过回执”的策略 1。

**Architecture:** 受理层（`PostgresConversationStore.begin`）作为唯一待答校验与 `UserAnswer` 构造点，通过 `AcceptedRun` 将 `UserAnswer` 透传给唯一顶层运行时 `ChatRuntime`。`ChatRuntime` 平级调度纯净的 `ReactAgent`（只接收只读 `ReactRunScope`、返回 `ReactRunResult`）与纯净的 `WorkflowRunner`（直接返回携带 `WorkflowPauseCommit` 的 `WorkflowExecutionResult`），两条路径统一产出 `ChatTurnResult` 并汇合到同一段终态落库与 SSE 收尾逻辑。

**Tech Stack:** Java 21, Spring Boot 4 / Spring AI, MyBatis-Plus, FastJSON2, JUnit 5, Maven multi-module (`model`, `persistence`, `tool`, `runtime`, `app`).

**Spec:** `docs/superpowers/specs/2026-12-30-react-workflow-decoupling-design.md`

## Global Constraints

- 禁止防御性编程；一定要直白清楚地表达业务目的和逻辑。
- 禁止使用 `var` 来声明 Java 变量。
- 禁止内部类（Builder 除外）：所有新增类型必须定义为独立文件中的顶层类型，不得使用成员内部类、局部类、匿名类或嵌套的 record、enum、interface；生产代码和测试代码均遵守此规则。
- 除数据库 Entity 外，纯数据、无业务逻辑的类统一放在 `model` module 中，按使用域组织为 `com.dataagent.model.<使用域>`；包含业务逻辑或具体实现的类型放在承担该职责的 module 和对应业务 package 中。
- 不修改数据库表结构与前端 SSE 事件协议；不兼容历史旧快照 JSON。
- `ReactAgent` 与 `ToolBatchExecutor` 不得直接或间接依赖 `WorkflowRunner`。

## Review Focus

1. **同一工具批次中 `ask_user` 或 `startWorkFlow` 之后存在多个尾部工具调用**：恢复拿到结果后，尾部所有调用按原顺序补写 `TOOL_SKIPPED = "true"` 的跳过回执（不实际执行该工具），并组装完整 `ToolResponseMessage` 与原 `AssistantMessage.getToolCalls()` 的 `tool_call_id` 一一闭合（由 Task 3 `ChatRuntimeTest.interruptingAskUserOrWorkflowSkipsTrailingCallsInSameBatch` 覆盖）。
2. **工作流完成后，主 Agent 在总结轮次中再次调用 `startWorkFlow` 或 `ask_user`**：`ChatRuntime` 的平级循环能承接第二次工作流交接或新的 `ask_user` 待答，不递归嵌套、不丢失 `PendingToolBatch`（由 Task 3 `ChatRuntimeTest.mainAgentCanAskUserOrStartAnotherWorkflowDuringSummary` 覆盖）。
3. **工作流连续两次暂停（如子 Agent 调 `ask_user` 暂停 → 用户回答后流转到 `review` 人工节点再次暂停）**：单轮恢复仅向首个恢复节点消费 `UserAnswer`，推进到下一节点时传入 `null`，不把上一轮回答误传给后续人工节点（由 Task 3 `ChatRuntimeTest.consecutiveAgentAndHumanPausesDoNotReusePreviousAnswer` 覆盖）。
4. **普通对话通过 `ask_user` 确认需求后再调用 `startWorkFlow`**：`ChatRuntime` 启动工作流时从 `chatState` 提取最近的 `UserMessage` 原文拼接 `confirmedRequest`，而不是错把 `ask_user` 的短答复当作原始需求（由 Task 3 `ChatRuntimeTest.workflowStartedAfterAskUserUsesLatestUserMessageAsRequest` 覆盖）。
5. **会话无待答问题却收到非空 `questionReply`，或回复了错误的 `toolCallId`**：受理层 `PostgresConversationStore.begin` 与 `ChatRuntime.run` 统一抛 `StaleQuestionReplyException`，且 `ask_user` 恢复后若当轮模型失败，不写入半截 `checkpointAfterChatAnswer` 污染原待答快照（由 Task 4 `PersistenceNamingIntegrationTest` 待答校验与失败回退断言覆盖）。

---

### Task 1: Model 模块契约重构与精简

**Files:**
- Create: `backend/model/src/main/java/com/dataagent/model/agent/ReactRunScope.java`
- Create: `backend/model/src/main/java/com/dataagent/model/agent/ReactRunResult.java`
- Create: `backend/model/src/main/java/com/dataagent/model/agent/ChatTurnResult.java`
- Create: `backend/model/src/main/java/com/dataagent/model/chat/PendingBatchMode.java`
- Modify: `backend/model/src/main/java/com/dataagent/model/agent/AcceptedRun.java:1-10`
- Modify: `backend/model/src/main/java/com/dataagent/model/chat/PendingToolBatch.java:1-81`
- Modify: `backend/model/src/main/java/com/dataagent/model/workflow/WorkflowExecutionResult.java:1-18`
- Modify: `backend/model/src/main/java/com/dataagent/model/workflow/WorkflowSnapshot.java:1-50`
- Delete: `backend/model/src/main/java/com/dataagent/model/exception/ToolScopeChangedException.java`
- Test: `backend/model/src/test/java/com/dataagent/model/workflow/WorkflowSnapshotTest.java`

**Interfaces:**
- Consumes: `RunContext`, `AgentLoopState`, `PendingQuestion`, `UserAnswer`, `StartWorkflowResult`, `ToolBatchOrigin`, `WorkflowPauseCommit`, `PausedAgentNode`.
- Produces:
  - `com.dataagent.model.agent.ReactRunScope`:
    - `public record ReactRunScope(String workflowName, String nodeVisitId)`
    - `public static ReactRunScope root()` -> `new ReactRunScope(null, null)`
    - `public static ReactRunScope workflowNode(WorkflowSnapshot snapshot)` -> `new ReactRunScope(snapshot.workflowName(), snapshot.nodeVisitId())`
    - `public boolean isRoot()` -> `workflowName == null`
    - `public boolean inWorkflow()` -> `workflowName != null`
  - `com.dataagent.model.agent.ReactRunResult`:
    - `public record ReactRunResult(StartWorkflowResult workflowHandoff)`
    - `public static ReactRunResult finished()` -> `new ReactRunResult(null)`
    - `public static ReactRunResult handoff(StartWorkflowResult workflowHandoff)`
    - `public boolean isWorkflowHandoff()` -> `workflowHandoff != null`
  - `com.dataagent.model.agent.ChatTurnResult`:
    - `public record ChatTurnResult(PendingQuestion pendingQuestion, WorkflowPauseCommit pauseCommit)`
    - `public static ChatTurnResult completed()` -> `new ChatTurnResult(null, null)`
    - `public static ChatTurnResult awaitingChat(PendingQuestion question)` -> `new ChatTurnResult(question, null)`
    - `public static ChatTurnResult awaitingWorkflow(WorkflowPauseCommit pauseCommit)` -> `new ChatTurnResult(pauseCommit.next().pendingQuestion(), pauseCommit)`
  - `com.dataagent.model.chat.PendingBatchMode`:
    - `public enum PendingBatchMode { AWAITING_USER_ANSWER, AWAITING_WORKFLOW }`
  - `com.dataagent.model.agent.AcceptedRun`:
    - `public record AcceptedRun(RunContext context, AgentLoopState restoredChatState, WorkflowSnapshot claimedWorkflow, UserAnswer pendingAnswer)`
  - `com.dataagent.model.chat.PendingToolBatch`:
    - `public record PendingToolBatch(PendingBatchMode mode, PendingQuestion pendingQuestion, List<ToolResultPart> completedReceipts, ToolBatchOrigin origin, String fromWorkflowInstanceId)`
    - `public static PendingToolBatch awaitingUserAnswer(PendingQuestion pendingQuestion, List<ToolResultPart> completedReceipts, ToolBatchOrigin origin)`
    - `public static PendingToolBatch awaitingWorkflow(List<ToolResultPart> completedReceipts, ToolBatchOrigin origin, String workflowInstanceId)`
    - `public boolean isWorkflowPause()` -> `mode == PendingBatchMode.AWAITING_WORKFLOW`
    - `public PendingToolBatch withWorkflowInstanceId(String workflowInstanceId)`
    - `public PendingToolBatch withOriginSequence(int assistantMessageSequence)`
    - `public AssistantMessage.ToolCall pausedToolCall(AssistantMessage batch)`（校验 `completedReceipts` 前缀 ID 与 `batch.getToolCalls()` 一致；`AWAITING_USER_ANSWER` 要求下一项为 `"ask_user"` 且 ID 等于 `pendingQuestion.toolCallId()`；`AWAITING_WORKFLOW` 要求下一项为 `"startWorkFlow"`）
  - `com.dataagent.model.workflow.WorkflowExecutionResult`:
    - `public record WorkflowExecutionResult(WorkflowPauseCommit pauseCommit, String result)`
    - `public static WorkflowExecutionResult paused(WorkflowPauseCommit pauseCommit)`
    - `public static WorkflowExecutionResult completed(String result)`
    - `public boolean isPaused()` -> `pauseCommit != null`
    - `public String workflowInstanceId()` -> `pauseCommit == null ? null : pauseCommit.next().instanceId()`
  - `com.dataagent.model.workflow.WorkflowSnapshot`:
    - `public record WorkflowSnapshot(String instanceId, long instanceVersion, String workflowName, int definitionVersion, String nodeId, String nodeVisitId, Map<String, Object> variables, PausedAgentNode pausedAgent, PendingQuestion humanQuestion)`（共 9 个组件，移除 `pendingAnswer`）

- [ ] **Step 1: 更新 `WorkflowSnapshotTest.java` 先写出新契约测试**

在 `backend/model/src/test/java/com/dataagent/model/workflow/WorkflowSnapshotTest.java` 中更新 `WorkflowSnapshot` 组件数量与 `PendingToolBatch.awaitingUserAnswer(...)` 调用，并新增契约测试方法：

```java
    @Test
    void snapshotHasNineComponentsWithoutPendingAnswerAndModelsExposeFlatContracts() {
        WorkflowSnapshot started = WorkflowSnapshot.start("demo", 1, "spec", Map.of("k", "v"));
        assertEquals(9, WorkflowSnapshot.class.getRecordComponents().length);
        ReactRunScope rootScope = ReactRunScope.root();
        assertTrue(rootScope.isRoot());
        assertFalse(rootScope.inWorkflow());
        ReactRunScope nodeScope = ReactRunScope.workflowNode(started);
        assertFalse(nodeScope.isRoot());
        assertTrue(nodeScope.inWorkflow());
        assertEquals("demo", nodeScope.workflowName());
        assertEquals(started.nodeVisitId(), nodeScope.nodeVisitId());

        assertFalse(ReactRunResult.finished().isWorkflowHandoff());
        StartWorkflowResult start = new StartWorkflowResult("demo", "需求");
        assertSame(start, ReactRunResult.handoff(start).workflowHandoff());

        PendingQuestion reviewQ = new PendingQuestion("r1", "审阅", List.of());
        WorkflowPauseCommit pause = new WorkflowPauseCommit(started, started.withHumanQuestion(reviewQ, Map.of()));
        WorkflowExecutionResult paused = WorkflowExecutionResult.paused(pause);
        assertTrue(paused.isPaused());
        assertEquals(started.instanceId(), paused.workflowInstanceId());
        assertSame(reviewQ, ChatTurnResult.awaitingWorkflow(pause).pendingQuestion());

        AssistantMessage batchMsg = AssistantMessage.builder().toolCalls(List.of(
                new AssistantMessage.ToolCall("c1", "function", "echo", "{}"),
                new AssistantMessage.ToolCall("c2", "function", "startWorkFlow", "{}"))).build();
        ToolResultPart c1Receipt = new ToolResultPart("c1", "echo", List.of(TextPart.of("ok")), false, null, Map.of());
        PendingToolBatch wfBatch = PendingToolBatch.awaitingWorkflow(List.of(c1Receipt), new ToolBatchOrigin("run-1", 1), null)
                .withWorkflowInstanceId(started.instanceId());
        assertTrue(wfBatch.isWorkflowPause());
        assertEquals(started.instanceId(), wfBatch.fromWorkflowInstanceId());
        assertEquals("c2", wfBatch.pausedToolCall(batchMsg).id());
    }
```

- [ ] **Step 2: 运行 `model` 测试确认编译失败**

Run: `mvn -pl model test`
Expected: FAIL（找不到 `ReactRunScope`、`ReactRunResult`、`ChatTurnResult`、`PendingToolBatch.awaitingWorkflow` 等符号）。

- [ ] **Step 3: 创建 4 个独立顶层 model 文件并重构 4 个现有 model 类型，删除 `ToolScopeChangedException.java`**

按 **Interfaces** 块中列出的完整包名与方法签名实现：
- 新建 `ReactRunScope.java`、`ReactRunResult.java`、`ChatTurnResult.java`、`PendingBatchMode.java`。
- 修改 `AcceptedRun.java`、`PendingToolBatch.java`、`WorkflowExecutionResult.java`、`WorkflowSnapshot.java`。
- 删除 `backend/model/src/main/java/com/dataagent/model/exception/ToolScopeChangedException.java`。

- [ ] **Step 4: 运行 `model` 模块测试验证通过**

Run: `mvn -pl model test`
Expected: BUILD SUCCESS，所有测试 PASS。

- [ ] **Step 5: 提交 Task 1**

```bash
git add backend/model
git commit -m "refactor(model): 精简 ReAct 与 Workflow 平级交互契约并移除旧兼容字段"
```

---

### Task 2: Persistence 模块编解码与工作流持久化简化

**Files:**
- Modify: `backend/persistence/src/main/java/com/dataagent/persistence/service/CheckpointJsonCodec.java:16-100`
- Modify: `backend/persistence/src/main/java/com/dataagent/persistence/service/WorkflowInstancePersistenceService.java:37-112,163-210`
- Test: `backend/persistence/src/test/java/com/dataagent/persistence/service/PendingToolBatchCodecTest.java`

**Interfaces:**
- Consumes: Task 1 的 `PendingBatchMode`, `PendingToolBatch`, `WorkflowSnapshot`.
- Produces:
  - `CheckpointJsonCodec.encodePendingBatch(PendingToolBatch batch)`：输出 JSON 键集合固定为 `{"mode", "completedPrefix", "originRunId", "originAssistantSequence", "fromWorkflowInstanceId", "question"}`（当 `isWorkflowPause()` 为 `true` 时不写 `"question"` 或置为 `null`；不再写入 `"allowedToolNames"`）；移除不再使用的 `encodeReply` / `decodeReply` / `encodeAnswer` / `decodeAnswer`。
  - `CheckpointJsonCodec.restorePendingBatch(AgentLoopState state, JSONObject stored)`：按 `PendingBatchMode.valueOf(stored.getString("mode"))` 恢复 `PendingToolBatch`，不再兼容旧字段 `"workflowInstanceId"` 或 `"allowedToolNames"`。
  - `WorkflowInstancePersistenceService.start(AccountIdentity identity, String sessionId, String runId, WorkflowSnapshot snapshot)`：返回值改为 `void`。
  - `WorkflowInstancePersistenceService.claim(UUID userId, String sessionId, String runId, WorkflowSnapshot waiting)`：移除 `UserAnswer` 参数，不再改写 `workflow_snapshot_json`，仅将 `ownerRunId` 设为 `runId`、`workflowStatus` 设为 `"RUNNING"` 并递增版本号，返回 `waiting.withVersion(waiting.instanceVersion() + 1)`。
  - `WorkflowInstancePersistenceService.encodeSnapshot` / `decodeSnapshot`：JSON 键集合固定为 `{"node", "visitId", "data", "activeReact", "directQuestion"}`（移除 `"answer"`）。

- [ ] **Step 1: 重写 `PendingToolBatchCodecTest.java` 中的新协议断言**

删除 `PendingToolBatchCodecTest.java` 中测试旧兼容的 `answeredChatKeepsNullQuestionForRetry`、`restoresWorkflowPauseFromLegacyInstanceId`、`workflowAnswerRoundTripsCleanly`，更新其余用例以断言新 JSON 结构：

```java
    @Test
    void askUserPendingBatchRoundTripsWithExplicitMode() {
        PendingToolBatch batch = PendingToolBatch.awaitingUserAnswer(question(), List.of(), new ToolBatchOrigin("run-1", 3));
        JSONObject stored = CheckpointJsonCodec.readObject(CheckpointJsonCodec.write(CheckpointJsonCodec.encodePendingBatch(batch)));
        assertEquals(Set.of("mode", "question", "completedPrefix", "originRunId",
                "originAssistantSequence", "fromWorkflowInstanceId"), stored.keySet());
        assertEquals("AWAITING_USER_ANSWER", stored.getString("mode"));
        AgentLoopState restored = new AgentLoopState(List.of());
        CheckpointJsonCodec.restorePendingBatch(restored, stored);
        assertEquals(PendingBatchMode.AWAITING_USER_ANSWER, restored.getPendingToolBatch().mode());
        assertEquals(question(), restored.pendingQuestion());
    }

    @Test
    void workflowPauseRoundTripsWithExplicitModeAndSnapshotOmitsAnswerKey() {
        ToolResultPart first = new ToolResultPart("call-1", "git_search", List.of(TextPart.of("失败")), true, null, Map.of());
        PendingToolBatch batch = PendingToolBatch.awaitingWorkflow(List.of(first), new ToolBatchOrigin("run-1", 3), "wf-42");
        JSONObject stored = CheckpointJsonCodec.readObject(CheckpointJsonCodec.write(CheckpointJsonCodec.encodePendingBatch(batch)));
        AgentLoopState restored = new AgentLoopState(List.of(batchMessage(Map.of())));
        CheckpointJsonCodec.restorePendingBatch(restored, stored);
        assertEquals(PendingBatchMode.AWAITING_WORKFLOW, restored.getPendingToolBatch().mode());
        assertEquals("wf-42", restored.getPendingToolBatch().fromWorkflowInstanceId());
        assertTrue(restored.getPendingToolBatch().isWorkflowPause());

        WorkflowSnapshot snapshot = WorkflowSnapshot.start("demo", 1, "review", Map.of("spec", "s1"))
                .withHumanQuestion(question(), Map.of("spec", "s1"));
        JSONObject wfJson = CheckpointJsonCodec.readObject(WorkflowInstancePersistenceService.encodeSnapshot(snapshot));
        assertEquals(Set.of("node", "visitId", "data", "activeReact", "directQuestion"), wfJson.keySet());
    }
```

- [ ] **Step 2: 运行 `persistence` 模块测试确认失败**

Run: `mvn -pl model,persistence test`
Expected: FAIL（`CheckpointJsonCodec` 与 `WorkflowInstancePersistenceService` 仍引用已删除的 `allowedToolNames` / `pendingAnswer`）。

- [ ] **Step 3: 修改 `CheckpointJsonCodec.java` 与 `WorkflowInstancePersistenceService.java`**

按 **Interfaces** 块签名更新编解码、`void start(...)` 与无 `UserAnswer` 参数的 `claim(...)`。

- [ ] **Step 4: 运行 `persistence` 模块测试验证通过**

Run: `mvn -pl model,persistence test`
Expected: BUILD SUCCESS，`PendingToolBatchCodecTest` 全部 PASS。

- [ ] **Step 5: 提交 Task 2**

```bash
git add backend/persistence
git commit -m "refactor(persistence): 工作流 start 改为 void，移除快照 answer 与旧兼容编解码"
```

---

### Task 3: Runtime 模块 — 平级双引擎、策略 1 批次截断与统一顶层调度

**Files:**
- Delete: `backend/runtime/src/main/java/com/dataagent/runtime/agent/RunWorkflowTrack.java`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/persistence/ConversationStore.java:14-29`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/agent/RunPersistence.java:55-65`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/agent/RunExecution.java:15-31`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/hook/Hook.java:22-25`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/hookImpl/MemoryTagsHook.java:23-28`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/hookImpl/ConversationSummarizerHook.java:66-107`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/agent/ModelStreamCaller.java:80-109`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/toolexecutor/ToolBatchExecutor.java:43-230`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/agent/ReactAgent.java:71-119`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/workflow/WorkflowGraph.java:64-153`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/workflow/WorkflowRunner.java:19-85`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/agent/ChatRuntime.java:32-119`
- Test: `backend/runtime/src/test/java/com/dataagent/runtime/agent/RecordingConversationStore.java`
- Test: `backend/runtime/src/test/java/com/dataagent/runtime/agent/RecordingHook.java`
- Test: `backend/runtime/src/test/java/com/dataagent/runtime/prompt/ConversationSummarizerTest.java`
- Test: `backend/runtime/src/test/java/com/dataagent/runtime/agent/AgentExtensionsTest.java`
- Test: `backend/runtime/src/test/java/com/dataagent/runtime/agent/MemoryBatchTest.java`
- Test: `backend/runtime/src/test/java/com/dataagent/runtime/workflow/WorkflowNodeContextTest.java`
- Test: `backend/runtime/src/test/java/com/dataagent/runtime/agent/ChatRuntimeTest.java`

**Interfaces:**
- Consumes: Task 1 的 `AcceptedRun`, `ReactRunScope`, `ReactRunResult`, `ChatTurnResult`, `PendingBatchMode`, `PendingToolBatch`, `WorkflowExecutionResult`, `WorkflowSnapshot`.
- Produces:
  - `ConversationStore`:
    - `void startWorkflow(AccountIdentity identity, String sessionId, String runId, WorkflowSnapshot snapshot)`（改为 `void`）
    - 删除 `rejectWorkflowResume`（同步删除 `RunPersistence.rejectWorkflowResume`）
  - `RunExecution(RunContext context, Consumer<AgentEvent> events, ConversationStore store)`（删除 `RunWorkflowTrack` 字段与 `claimedWorkflow` 参数）
  - `Hook.beforeModel(RunExecution run, AgentLoopState state, ToolCallingChatOptions options, ReactRunScope scope)`
  - `ModelStreamCaller.call(RunExecution runExecution, AgentLoopState state, Map<String, AgentTool> tools, Map<String, Object> attributes, ToolCallingChatOptions options, ReactRunScope scope)`
  - `ToolBatchExecutor(RunExecution runExecution, AgentLoopState state, Map<String, AgentTool> tools, ToolExecutor executor, ReactRunScope scope)`:
    - `public static final String INTERRUPTED_SKIP_REASON = "因前序工具中断了本批次，本调用未执行，请结合最新结果决定是否重新调用";`
    - `public ReactRunResult execute(AssistantMessage reply, ToolCallingChatOptions options)`
    - `public void resumeChatAnswer(UserAnswer answer)`
    - `public void completeWorkflowCall(String workflowResult, long durationMs, String receivedAt)`
  - `ReactAgent`:
    - `public ReactRunResult run(RunExecution runExecution, AgentLoopState state, UserAnswer answer, ReactRunScope scope)`
    - `public ReactRunResult resumeAfterWorkflow(RunExecution runExecution, AgentLoopState state, String workflowResult, long durationMs, String receivedAt)`
  - `WorkflowGraph`:
    - `WorkflowSnapshot step(WorkflowSnapshot snapshot, UserAnswer answer, RunExecution runExecution)`
    - `WorkflowNodeProgress completedNode(WorkflowSnapshot current, WorkflowSnapshot next, UserAnswer consumedAnswer, boolean stopped)`
  - `WorkflowRunner`:
    - `public WorkflowExecutionResult start(RunExecution runExecution, StartWorkflowResult start, String userInput)`
    - `public WorkflowExecutionResult resume(RunExecution runExecution, WorkflowSnapshot claimed, UserAnswer answer)`
  - `ChatRuntime`:
    - `public void run(AcceptedRun acceptedRun, String userInput, Consumer<AgentEvent> events)`

- [ ] **Step 1: 在 `WorkflowNodeContextTest.java` 与 `ChatRuntimeTest.java` 编写平级调度与策略 1 测试（覆盖 Review Focus #1–#4）**

1. 更新 `WorkflowNodeContextTest.java` 中 `graph.step(snapshot, answer, null)` 三参签名。
2. 更新 `ChatRuntimeTest.java`、`AgentExtensionsTest.java`、`MemoryBatchTest.java`、`ConversationSummarizerTest.java`、`RecordingConversationStore.java`、`RecordingHook.java` 中的新签名，删除已废弃的 `ToolScopeChangedException` / `rejectWorkflowResume` / `retriedWorkflowUsesOriginalRequestAndWaitsForItsOwnAnswer` 测试，并在 `ChatRuntimeTest.java` 新增以下 4 个核心测试：

```java
    @Test
    void interruptingAskUserOrWorkflowSkipsTrailingCallsInSameBatch() {
        AtomicInteger trailingExecutions = new AtomicInteger();
        AgentTool sideEffect = new NamedStubToolCallback("write_action", input -> {
            trailingExecutions.incrementAndGet();
            return "executed";
        });
        WorkflowGraph graph = new WorkflowGraph("demo", 1);
        graph.addActionNode("done", ctx -> ctx.variables().put("result", "工作流完成"));
        graph.addEdge(WorkflowGraph.START, "done");
        graph.addEdge("done", WorkflowGraph.END);
        ReactAgent customAgent = new ReactAgent("assistant", "规则", agentModel(), agentHooks(), agentExecutor(),
                () -> Stream.of(new NamedStubToolCallback("echo"), sideEffect, new AskUserTool(),
                        new StartWorkflowTool(Map.of("demo", "演示"))));
        runtime = new ChatRuntime(Optional.of(customAgent), new WorkflowRunner(store, List.of(graph)), store);

        model.reply(batch(echo("first"), ask(), new ToolCall("tail-1", "function", "write_action", "{}")));
        chat("开始");
        assertEquals(0, trailingExecutions.get());

        model.reply(batch(start(), new ToolCall("tail-2", "function", "write_action", "{}")));
        model.reply(new AssistantMessage("全部完成"));
        UserAnswer answer = new UserAnswer(new QuestionReply("ask", null), "确认", "2026-12-01T00:00:00Z");
        runtime.run(new AcceptedRun(new RunContext(identity, "s", "r2", Map.of()), store.restoreChat(), null, answer),
                "确认", events::add);

        assertEquals(0, trailingExecutions.get());
        ToolResponseMessage afterAsk = (ToolResponseMessage) model.requests.get(1).getInstructions().get(3);
        assertEquals(List.of("first", "ask", "tail-1"), afterAsk.getResults().stream().map(ToolResultPart::id).toList());
        assertEquals("true", afterAsk.getResults().get(2).attributes().get(ConversationTranscript.TOOL_SKIPPED));
        ToolResponseMessage afterWf = (ToolResponseMessage) model.requests.get(2).getInstructions().get(5);
        assertEquals(List.of("start", "tail-2"), afterWf.getResults().stream().map(ToolResultPart::id).toList());
        assertEquals("true", afterWf.getResults().get(1).attributes().get(ConversationTranscript.TOOL_SKIPPED));
    }

    @Test
    void mainAgentCanAskUserOrStartAnotherWorkflowDuringSummary() {
        WorkflowGraph graph = new WorkflowGraph("demo", 1);
        graph.addActionNode("done", ctx -> ctx.variables().put("result", "草稿已提交"));
        graph.addEdge(WorkflowGraph.START, "done");
        graph.addEdge("done", WorkflowGraph.END);
        runtime = new ChatRuntime(Optional.of(agent), new WorkflowRunner(store, List.of(graph)), store);

        model.reply(batch(start()));
        model.reply(batch(ask()));
        chat("建模型");

        assertEquals("COMPLETED", store.workflowStatus);
        assertEquals(PendingBatchMode.AWAITING_USER_ANSWER, store.checkpoint.getPendingToolBatch().mode());
        assertEquals("ask", store.checkpoint.pendingQuestion().toolCallId());
    }

    @Test
    void consecutiveAgentAndHumanPausesDoNotReusePreviousAnswer() {
        WorkflowGraph graph = new WorkflowGraph("demo", 1);
        graph.addAgentNode("spec", agent.forNode("spec"), "分析：{request}", "spec");
        graph.addHumanNode("review", ctx -> new PendingQuestion("rev-1", "审阅：" + ctx.variables().get("spec"), List.of()),
                (ctx, ans) -> ctx.variables().put("result", "提交：" + ans.answerText()));
        graph.addEdge(WorkflowGraph.START, "spec");
        graph.addEdge("spec", "review");
        graph.addEdge("review", WorkflowGraph.END);
        runtime = new ChatRuntime(Optional.of(agent), new WorkflowRunner(store, List.of(graph)), store);

        model.reply(batch(start()));
        model.reply(batch(ask()));
        chat("需求");
        assertEquals("ask", store.workflow.pendingQuestion().toolCallId());

        model.reply(new AssistantMessage("口径已确认"));
        UserAnswer specAnswer = new UserAnswer(new QuestionReply("ask", null), "含税口径", "2026-12-01T00:00:00Z");
        runtime.run(new AcceptedRun(new RunContext(identity, "s", "r2", Map.of()),
                store.restoreChat(), store.workflow.withVersion(1), specAnswer), "含税口径", events::add);

        assertEquals("WAITING", store.workflowStatus);
        assertEquals("rev-1", store.workflow.pendingQuestion().toolCallId());
    }

    @Test
    void workflowStartedAfterAskUserUsesLatestUserMessageAsRequest() {
        WorkflowGraph graph = new WorkflowGraph("demo", 1);
        graph.addActionNode("done", ctx -> ctx.variables().put("result", "ok"));
        graph.addEdge(WorkflowGraph.START, "done");
        graph.addEdge("done", WorkflowGraph.END);
        runtime = new ChatRuntime(Optional.of(agent), new WorkflowRunner(store, List.of(graph)), store);

        model.reply(batch(ask()));
        chat("构建订单宽表模型");
        model.reply(batch(start()));
        model.reply(new AssistantMessage("完成"));
        UserAnswer answer = new UserAnswer(new QuestionReply("ask", null), "确认用 ods_order", "2026-12-01T00:00:00Z");
        runtime.run(new AcceptedRun(new RunContext(identity, "s", "r2", Map.of()), store.restoreChat(), null, answer),
                "确认用 ods_order", events::add);

        assertEquals("构建订单宽表模型\n已确认的对话上下文：确认需求", store.workflow.variables().get("request"));
    }
```

- [ ] **Step 2: 运行 `runtime` 测试确认编译失败**

Run: `mvn -pl model,tool,runtime test`
Expected: FAIL（`runtime` 生产代码仍引用 `RunWorkflowTrack` 和旧签名）。

- [ ] **Step 3: 删除 `RunWorkflowTrack` 并重构 `RunExecution`、`ConversationStore`、`Hook`、`ModelStreamCaller`、`ToolBatchExecutor`、`ReactAgent`**

1. 删除 `RunWorkflowTrack.java`；更新 `ConversationStore`、`RunPersistence`、`RunExecution`。
2. 在 `Hook.beforeModel`、`MemoryTagsHook`、`ConversationSummarizerHook`、`ModelStreamCaller.call` 中增加 `ReactRunScope scope` 参数（`publish = scope.isRoot()`，`visitId = scope.nodeVisitId()`）。
3. 在 `ToolBatchExecutor` 中移除 `WorkflowRunner`，按策略 1 实现 `execute(...)`、`resumeChatAnswer(UserAnswer)` 与 `completeWorkflowCall(String, long, String)`，共用 `finishPausedBatch` 为同批剩余调用写入 `INTERRUPTED_SKIP_REASON` + `TOOL_SKIPPED = "true"` 并推进序号与 `toolCommitted` 事件。
4. 在 `ReactAgent` 中实现 `run(...)` 与 `resumeAfterWorkflow(...)`，共用 `executeWithHooks` 生命周期包装，确保总结轮次同样触发 `beforeAgent` / `afterAgent` / `onError`。

- [ ] **Step 4: 重构 `WorkflowGraph`、`WorkflowRunner` 与 `ChatRuntime`**

1. `WorkflowGraph.step(WorkflowSnapshot snapshot, UserAnswer answer, RunExecution runExecution)` 直接消费入参 `answer`，子 Agent 节点传入 `ReactRunScope.workflowNode(snapshot)`。
2. `WorkflowRunner.start(...)` 只保留单一 `WorkflowSnapshot snapshot = graph.start(Map.of("request", request));`，调用 `store.startWorkflow(...)`，再进入 `drive(runExecution, snapshot, null)`；`drive` 在首步消费 `initialAnswer` 后立即将局部 `pendingAnswer` 置为 `null`，暂停时返回 `WorkflowExecutionResult.paused(new WorkflowPauseCommit(current, next))`。
3. `ChatRuntime.run(AcceptedRun acceptedRun, String userInput, Consumer<AgentEvent> events)`：
   - 入口统一提取当前唯一 `PendingQuestion`（`claimedWorkflow != null ? claimedWorkflow.pendingQuestion() : chatState.pendingQuestion()`）并校验 `acceptedRun.pendingAnswer()`，不匹配统一抛 `StaleQuestionReplyException`。
   - `claimedWorkflow != null` 走 `runWorkflowTurn(...)` 直达 `workflows.resume(...)`；否则走 `runChatTurn(...)`（`answer == null` 时追加 `UserMessage(userInput)`）。
   - 两条分支共用 `driveWorkflowAndSummarize(...)`（启动新工作流时从 `chatState.messages()` 取最近一条 `UserMessage` 文本传入 `workflows.start`；工作流暂停时调用 `chatState.setPendingToolBatch(chatState.getPendingToolBatch().withWorkflowInstanceId(pause.next().instanceId()))` 并返回 `ChatTurnResult.awaitingWorkflow(pause)`；工作流完成时调用 `agent.resumeAfterWorkflow(...)`）。
   - 统一由 `finishTurn(runExecution, chatState, turnResult)` 提交终态与推送 SSE。

- [ ] **Step 5: 运行 `runtime` 模块全部测试验证通过**

Run: `mvn -pl model,tool,runtime test`
Expected: BUILD SUCCESS，`runtime` 所有测试 PASS。

- [ ] **Step 6: 提交 Task 3**

```bash
git add backend/runtime
git commit -m "refactor(runtime): 顶层平级调度 ReAct 与 Workflow，落地策略 1 并删除 RunWorkflowTrack"
```

---

### Task 4: App 模块受理层答复归一与全量集成测试同步

**Files:**
- Modify: `backend/app/src/main/java/com/dataagent/app/PostgresConversationStore.java:78-181,272-317`
- Modify: `backend/app/src/main/java/com/dataagent/app/api/ChatService.java:73-81`
- Test: `backend/app/src/test/java/com/dataagent/app/workflow/WorkflowTestConversationStore.java`
- Test: `backend/app/src/test/java/com/dataagent/app/PostgresConversationStoreContractTest.java`
- Test: `backend/app/src/test/java/com/dataagent/app/workflow/DbtModelingWorkflowTest.java`
- Test: `backend/app/src/test/java/com/dataagent/app/config/MemoryToolScopeTest.java`
- Test: `backend/app/src/test/java/com/dataagent/app/config/WebSearchToolScopeTest.java`
- Test: `backend/app/src/test/java/com/dataagent/app/config/OdsToolScopeTest.java`
- Test: `backend/app/src/test/java/com/dataagent/app/config/KnowledgeToolScopeTest.java`
- Test: `backend/app/src/test/java/com/dataagent/app/persistence/PersistenceNamingIntegrationTest.java`

**Interfaces:**
- Consumes: Task 1–3 的 `AcceptedRun`, `ReactRunScope`, `WorkflowInstancePersistenceService`, `ConversationStore`, `ChatRuntime`.
- Produces:
  - `PostgresConversationStore.begin(AccountIdentity identity, ChatRequest request)` 返回 4 参 `AcceptedRun(runContext, state, claimedWorkFlow, pendingAnswer)`
  - `PostgresConversationStore.startWorkflow(AccountIdentity identity, String sessionId, String runId, WorkflowSnapshot snapshot)` 返回 `void`
  - 删除 `PostgresConversationStore.checkpointAfterChatAnswer` 与 `PostgresConversationStore.rejectWorkflowResume`

- [ ] **Step 1: 更新 `app` 模块测试代码适配新签名并补充待答归一断言（覆盖 Review Focus #5）**

1. 在 `WorkflowTestConversationStore.java` 中将 `startWorkflow` 改为 `void` 并删除 `rejectWorkflowResume`。
2. 在 `MemoryToolScopeTest.java`、`WebSearchToolScopeTest.java`、`OdsToolScopeTest.java`、`KnowledgeToolScopeTest.java` 中将 `new RunExecution(...)` 改为 3 参构造、`agent.run(...)` 第 4 参改为 `ReactRunScope.root()`。
3. 在 `DbtModelingWorkflowTest.java` 中更新 `runTurn`：当 `reply != null` 时构造 `UserAnswer` 填入 4 参 `AcceptedRun`，并调用 3 参 `runtime.run(accepted, message, events::add)`。
4. 在 `PostgresConversationStoreContractTest.java` 与 `PersistenceNamingIntegrationTest.java` 中：
   - 将 `store.startWorkflow(...)` / `workflows.start(...)` 调用改为 `void`（直接使用传入的 `WorkflowSnapshot` 变量）；
   - 将 `runtime.run(accepted, text, reply, consumer)` 改为 `runtime.run(accepted, text, consumer)`；
   - 删除针对 `ToolScopeChangedException` / `rejectWorkflowResume` 的旧用例，保留并校验无待答传 `questionReply` 或错传 `toolCallId` 时 `store.begin(...)` 统一抛 `StaleQuestionReplyException`，以及 `ask_user` 回答轮次若运行失败时原待答 checkpoint 未被半截改写。

- [ ] **Step 2: 重构 `PostgresConversationStore.java` 与 `ChatService.java`**

1. 在 `PostgresConversationStore` 中抽取 `private static PendingQuestion resolvePendingQuestion(PendingToolBatch pendingBatch, WorkflowSnapshot waitingWorkflow)`，供 `begin(...)` 与 `getConversationHistoryView(...)` 共用：
   - `pendingBatch == null` 返回 `null`；
   - `pendingBatch.isWorkflowPause()` 时，若 `matchesWaitingWorkflow(pendingBatch, waitingWorkflow)` 返回 `waitingWorkflow.pendingQuestion()`，否则返回 `null`；
   - 否则返回 `pendingBatch.pendingQuestion()`。
2. 在 `PostgresConversationStore.begin(...)` 中：
   - 若 `pendingBatch != null && pendingBatch.isWorkflowPause()` 且 `!matchesWaitingWorkflow(...)`，先 `state = closeExpiredWorkflowPause(state)`（内部改用 `pending.pausedToolCall(batch)`）。
   - 用 `resolvePendingQuestion(state == null ? null : state.getPendingToolBatch(), workflowSnapshot)` 拿到唯一 `PendingQuestion`；
   - 统一校验一次并构造 `UserAnswer pendingAnswer`（无待答时要求 `questionReply == null`，否则要求 `pendingQuestion.accepts(questionReply, question)`，失败统一抛 `StaleQuestionReplyException`）；
   - 删除 `checkpointAfterChatAnswer` 及其写入调用；
   - 调用无 `UserAnswer` 参数的 `workflowStore.claim(userId, sessionId, runId, workflowSnapshot)`；
   - 返回 `new AcceptedRun(runContext, state, claimedWorkFlow, pendingAnswer)`。
3. `PostgresConversationStore.startWorkflow` 改为 `void`；删除 `rejectWorkflowResume`。
4. `ChatService.stream` 第 77 行改为 `runtime.run(acceptedRun, message, eventSink::tryEmitNext);`。

- [ ] **Step 3: 运行全量 Maven 测试验证**

Run: `mvn test`
Expected: 全仓 5 个模块（`model`, `persistence`, `tool`, `runtime`, `app`）全部编译通过且单元测试 PASS。（若当前远程沙箱因 Maven Central 429 无法拉取依赖，需核对全部改动无残留旧符号并在有缓存环境执行 `mvn test`。）

- [ ] **Step 4: 提交 Task 4**

```bash
git add backend/app docs/superpowers
git commit -m "refactor(app): 受理层统一外部答复校验与构造，完成 ReAct 与 Workflow 平级解耦"
```
