# Agent Runtime Simplification (Items 1-4) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Simplify the Agent Runtime across four scoped pillars: single-row `chat_checkpoint` + atomic workflow pause commit, business decoupling of ODS/Memory from `runtime` + graceful unauthorized tool errors, consistent workflow sub-agent public history & iteration tracking, and declarative structured `WorkflowGraph` nodes without exception-based replay.

**Architecture:** All changes preserve external HTTP/SSE contracts and existing uncommitted working tree edits (`MemoryTagsHook`, `V35`, etc.). Pure data models live in `backend/model`, Flyway `V36` & MyBatis-Plus persistence live in `backend/persistence`, generic ReAct & Workflow execution live in `backend/runtime`, and business workflows & interceptors (`DbtModelingWorkflow`, `DbtOdsStopInterceptor`, `PostgresConversationStore`) live in `backend/app`.

**Tech Stack:** Java 17, Spring Boot 4.2, Spring AI 2.1, MyBatis-Plus 3.5, Flyway, PostgreSQL, Fastjson2 (retained per scope), JUnit 5, Maven (`.\mvnw.cmd`).

**Spec:** `docs/superpowers/specs/2026-12-28-agent-runtime-simplification-design.md`

## Global Constraints

- 禁止防御性编程；代码直白表达业务目的和逻辑。
- 禁止使用 `var` 声明 Java 变量（生产代码和测试代码均遵守）。
- 禁止任何内部类（成员内部类、局部类、匿名类、嵌套 record/enum/interface），仅允许 Builder 作为静态内部类（生产代码和测试代码均遵守）。
- 除数据库 Entity 留 `persistence` 外，纯数据无业务逻辑类型统一放在 `model` 模块 `com.dataagent.model.<域>` 包下。
- 保持对外 HTTP / SSE API（`AgentEvent`、`ConversationHistoryResponse`、`PendingQuestion`）100% 向后兼容；不改动前端代码。
- 保留工作区中现有的未提交文件改动（`MemoryTagsHook`、`V35` 等），不得回滚。
- 仅实现设计文档 3.1 - 3.4 四项，不做 3.5（SSE 取消）与 3.6（JSON 库统一/独立死代码清理）。

## Review Focus

- **Single-row checkpoint soft-delete cascade**: When `chat_checkpoint` is updated in place to a new `run_id`, soft-deleting `chat_session` cascades to `chat_run` which cascades to `chat_checkpoint` by `run_id`; `V36` migration must also deduplicate multi-row sessions cleanly without violating the new partial unique index.
- **Atomic workflow pause vs rollback on failure**: If `finishCompleted` fails before committing a paused workflow, the `workflow_instance` remains `RUNNING` and `finishIncomplete` transitions it to `FAILED`, leaving no orphan `WAITING` instance.
- **Repeated `confirmCommit` -> `lookupCommit` loop in `DbtModelingWorkflow`**: When `lookupCommit` still returns `UNKNOWN`, routing back to `confirmCommit` creates a fresh `nodeVisitId` and displays a fresh `PendingQuestion` without reusing stale `directQuestion` or `answer`.
- **Unauthorized tool call in both main chat and workflow nodes**: Hallucinated or excluded tool names must never execute and must return `isError = true` receipts (with `"Error: 工作流只能查询长期记忆"` for workflow memory writes and `"Error: 工具未提供或无权调用：<name>"` otherwise), while cross-run `resume()` still throws `ToolScopeChangedException` if previously allowed trailing tools vanished.
- **Sub-agent `appendAssistant` stripping in `inWorkflow()`**: When a workflow sub-agent outputs reasoning + text + tool calls, `chat_message` stores only the tool calls (no leaked internal reasoning/text), while the sub-agent's internal `AgentState` keeps the full `AssistantMessage` intact for subsequent model iterations.

---

## Task 1: Model Layer Contracts (Workflow Pause Commit, Generic Batch Stop Signal, Simplified `WorkflowSnapshot`)

**Files:**
- Create: `backend/model/src/main/java/com/dataagent/model/workflow/WorkflowPauseCommit.java`
- Create: `backend/model/src/main/java/com/dataagent/model/tool/BatchStopSignal.java`
- Create: `backend/model/src/main/java/com/dataagent/model/tool/StopBatchResult.java`
- Modify: `backend/model/src/main/java/com/dataagent/model/tool/AgentTool.java`
- Modify: `backend/model/src/main/java/com/dataagent/model/tool/ToolExecutionResult.java`
- Modify: `backend/model/src/main/java/com/dataagent/model/agent/AgentState.java`
- Modify: `backend/model/src/main/java/com/dataagent/model/workflow/WorkflowSnapshot.java`
- Delete: `backend/model/src/main/java/com/dataagent/model/exception/WorkflowPausedException.java`
- Test: `backend/model/src/test/java/com/dataagent/model/workflow/WorkflowSnapshotTest.java`

**Interfaces:**
- Produces:
  - `public record WorkflowPauseCommit(WorkflowSnapshot current, WorkflowSnapshot next)`
  - `public record BatchStopSignal(String stopCode, String skipReason, boolean disableRootTools)`
  - `public record StopBatchResult(ToolResultPart receipt, BatchStopSignal signal) implements ToolExecutionResult`
  - `AgentTool.WORKFLOW_NAME = "workflowName"`
  - `AgentState.getStopCode()` / `AgentState.setStopCode(String)`
  - `WorkflowSnapshot(String instanceId, long instanceVersion, String workflowName, int definitionVersion, String nodeId, String nodeVisitId, @With AgentState nodeState, String activeAgentName, @With PendingQuestion directQuestion, @With UserAnswer answer)` (10 components; `activeVisitId` removed)

- [ ] **Step 1: Write the failing model unit test**

Create `backend/model/src/test/java/com/dataagent/model/workflow/WorkflowSnapshotTest.java`:
```java
package com.dataagent.model.workflow;

import com.dataagent.model.agent.AgentState;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.tool.BatchStopSignal;
import com.dataagent.model.tool.StopBatchResult;
import com.dataagent.model.tool.ToolExecutionResult;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;

import static org.junit.jupiter.api.Assertions.*;

class WorkflowSnapshotTest {
    @Test
    void snapshotTracksDirectAndAgentWaitingWithoutActiveVisitId() {
        WorkflowSnapshot started = WorkflowSnapshot.start("demo", 1, "spec", Map.of("k", "v"));
        assertEquals(10, WorkflowSnapshot.class.getRecordComponents().length);
        assertNull(started.activeAgentName());
        assertNull(started.pendingQuestion());

        PendingQuestion direct = new PendingQuestion("h1", "确认？", List.of());
        WorkflowSnapshot humanWait = started.withDirectQuestion(direct);
        assertEquals(direct, humanWait.pendingQuestion());

        AgentState agentState = new AgentState(List.of(), started.businessData());
        WorkflowSnapshot agentWait = started.withAgent("planner", agentState);
        assertEquals("planner", agentWait.activeAgentName());
        assertNull(agentWait.directQuestion());

        WorkflowPauseCommit pause = new WorkflowPauseCommit(started, humanWait);
        assertSame(started, pause.current());
        assertSame(humanWait, pause.next());
    }

    @Test
    void stopBatchResultImplementsToolExecutionResultAndAgentStateTracksStopCode() {
        ToolResultPart receipt = new ToolResultPart("c1", "ods_query", List.of(TextPart.of("err")), true, null, Map.of());
        BatchStopSignal signal = new BatchStopSignal("ODS_SOURCE_REQUIRED", "已跳过", true);
        ToolExecutionResult result = new StopBatchResult(receipt, signal);
        assertInstanceOf(StopBatchResult.class, result);

        AgentState state = new AgentState(List.of());
        assertNull(state.getStopCode());
        state.setStopCode("ODS_SOURCE_REQUIRED");
        assertEquals("ODS_SOURCE_REQUIRED", state.getStopCode());
    }
}
```

- [ ] **Step 2: Run model test to verify it fails to compile**

Run: `.\mvnw.cmd test -pl backend/model "-Dtest=WorkflowSnapshotTest"`
Expected: Compilation failure (missing `WorkflowPauseCommit`, `BatchStopSignal`, `StopBatchResult`, `AgentState.getStopCode`).

- [ ] **Step 3: Implement model records, update `AgentTool`, `ToolExecutionResult`, `AgentState`, `WorkflowSnapshot`, and delete `WorkflowPausedException`**

1. Create `WorkflowPauseCommit.java`, `BatchStopSignal.java`, `StopBatchResult.java` (all top-level public records in `backend/model`).
2. Add `String WORKFLOW_NAME = "workflowName";` to `AgentTool.java`.
3. Update `ToolExecutionResult.java` `permits` list to include `StopBatchResult`.
4. Add `@Getter @Setter private String stopCode;` to `AgentState.java`.
5. Remove `activeVisitId` component from `WorkflowSnapshot.java` and adjust `start`, `nextNode`, `withVersion`, `withAgent`.
6. Delete `WorkflowPausedException.java`.

- [ ] **Step 4: Run `backend/model` tests to verify they pass**

Run: `.\mvnw.cmd test -pl backend/model`
Expected: `BUILD SUCCESS`, all tests in `backend/model` pass.

---

## Task 2: Single-Row `chat_checkpoint` (`V36`), `WorkflowInstanceStore` Cleanup & Codec Update

**Files:**
- Create: `backend/persistence/src/main/resources/db/migration/V36__single_session_checkpoint.sql`
- Modify: `backend/persistence/src/main/java/com/dataagent/persistence/service/ChatCheckpointPersistenceService.java`
- Modify: `backend/persistence/src/main/java/com/dataagent/persistence/service/WorkflowInstanceStore.java`
- Test: `backend/persistence/src/test/java/com/dataagent/persistence/service/PendingToolBatchCodecTest.java`

**Interfaces:**
- Consumes: `WorkflowSnapshot` (10 components from Task 1)
- Produces:
  - `ChatCheckpointPersistenceService.getLatestCompleted(UUID userId, String sessionId)` — single SQL query with `EXISTS (SELECT 1 FROM chat_run ...)`
  - `ChatCheckpointPersistenceService.put(UUID userId, String sessionId, String runId, AgentState state)` — in-place upsert on `(user_id, session_id)` where `NOT is_deleted`
  - `WorkflowInstanceStore.INCOMPLETE_TARGET_STATUSES = List.of("RUNNING")`
  - `WorkflowInstanceStore.encodeSnapshot(WorkflowSnapshot)` — writes `"directQuestion"` when `activeAgentName == null`, omits duplicated top-level `"pending"` when `activeAgentName != null` (and removes `activeReact.visitId`)
  - `WorkflowInstanceStore` deletes `waitingWithAbnormalOwner()` and `interruptWaiting(...)`

- [ ] **Step 1: Update `PendingToolBatchCodecTest.java` for the new `WorkflowSnapshot` & deduplicated JSON format**

Update `PendingToolBatchCodecTest.java`:
- Remove `activeVisitId` argument from `new WorkflowSnapshot(...)` calls.
- Update `nodeStateKeepsLegacyKeys` -> `workflowFrameEncodesWithoutDuplicatedPending` asserting:
  - Top-level keys are `Set.of("node", "visitId", "data", "activeReact", "directQuestion", "answer")`;
  - `activeReact` keys are `Set.of("agentName", "iterations", "messages", "pendingBatch")`;
  - When `activeReact != null`, `json.get("directQuestion")` is `null`, and `decoded.pendingQuestion()` equals `decoded.nodeState().pendingQuestion()`.
- Add test `directHumanQuestionRoundTripsWithoutActiveReact` verifying `directQuestion` encodes/decodes cleanly when `activeReact == null`.
- Update `workflowAnswerUsesLegacyKeys` fixture to use `"directQuestion":null` and verify `decodeSnapshot` round-trips cleanly.

- [ ] **Step 2: Run persistence test to verify it fails**

Run: `.\mvnw.cmd test -pl backend/persistence "-Dtest=PendingToolBatchCodecTest"`
Expected: Compilation/assertion failure against old `WorkflowInstanceStore` and 11-arg `WorkflowSnapshot`.

- [ ] **Step 3: Create `V36__single_session_checkpoint.sql` and update `ChatCheckpointPersistenceService` & `WorkflowInstanceStore`**

1. Create `backend/persistence/src/main/resources/db/migration/V36__single_session_checkpoint.sql`:
   - Delete duplicate non-deleted `chat_checkpoint` rows per `(user_id, session_id)`, keeping the single row ordered by `(EXISTS (SELECT 1 FROM chat_run r WHERE r.user_id = c.user_id AND r.session_id = c.session_id AND r.run_id = c.run_id AND r.status = 'COMPLETED' AND NOT r.is_deleted)) DESC, c.checkpoint_id DESC`.
   - `DROP INDEX IF EXISTS chat_checkpoint_latest;`
   - `CREATE UNIQUE INDEX chat_checkpoint_one_per_session ON chat_checkpoint(user_id, session_id) WHERE NOT is_deleted;`
2. Update `ChatCheckpointPersistenceService.java`:
   - Remove `ChatRunPersistenceService` dependency (no longer needed!).
   - `getLatestCompleted(UUID userId, String sessionId)` uses single `lambdaQuery().eq(userId).eq(sessionId).exists("SELECT 1 FROM chat_run r WHERE r.user_id = chat_checkpoint.user_id AND r.session_id = chat_checkpoint.session_id AND r.run_id = chat_checkpoint.run_id AND r.status = 'COMPLETED' AND NOT r.is_deleted").oneOpt()`.
   - `put(UUID userId, String sessionId, String runId, AgentState state)` queries existing active row by `(userId, sessionId)`: if present, updates `runId`, `modelMessagesJson`, `pendingToolBatchJson`, `businessDataJson` via `updateById(existing)`; otherwise inserts a new row via `save(row)`.
3. Update `WorkflowInstanceStore.java`:
   - `INCOMPLETE_TARGET_STATUSES = List.of("RUNNING")`.
   - Remove `waitingWithAbnormalOwner()` and `interruptWaiting(...)`.
   - Update `encodeSnapshot` / `decodeSnapshot` to use `"directQuestion"` (only populated when `activeAgentName == null`), remove `"visitId"` inside `activeReact`, and match the 10-component `WorkflowSnapshot`.

- [ ] **Step 4: Run `backend/persistence` tests**

Run: `.\mvnw.cmd test -pl backend/persistence`
Expected: `BUILD SUCCESS`, all tests in `backend/persistence` pass.

---

## Task 3: Structured Workflow DSL (`WorkflowNode` / `WorkflowGraph` / `WorkflowNodeContext` / `WorkflowRunner`)

**Files:**
- Create: `backend/runtime/src/main/java/com/dataagent/runtime/workflow/WorkflowNode.java`
- Create: `backend/runtime/src/main/java/com/dataagent/runtime/workflow/WorkflowAgentNode.java`
- Create: `backend/runtime/src/main/java/com/dataagent/runtime/workflow/WorkflowHumanNode.java`
- Create: `backend/runtime/src/main/java/com/dataagent/runtime/workflow/WorkflowActionNode.java`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/workflow/WorkflowGraph.java`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/workflow/WorkflowNodeContext.java`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/workflow/WorkflowRunner.java`
- Test: `backend/runtime/src/test/java/com/dataagent/runtime/workflow/WorkflowNodeContextTest.java`

**Interfaces:**
- Consumes: `WorkflowSnapshot`, `WorkflowPauseCommit`, `RunState.recordWorkflowPause(WorkflowPauseCommit)` (wired together with Task 4 in `backend/runtime`)
- Produces:
  - `public sealed interface WorkflowNode permits WorkflowAgentNode, WorkflowHumanNode, WorkflowActionNode`
  - `WorkflowGraph.addAgentNode(String id, ReactAgent agent, String instructionTemplate, String outputKey)`
  - `WorkflowGraph.addAgentNode(String id, ReactAgent agent, String instructionTemplate, String outputKey, Consumer<WorkflowNodeContext> afterComplete)`
  - `WorkflowGraph.addHumanNode(String id, Function<WorkflowNodeContext, PendingQuestion> questionFactory, BiConsumer<WorkflowNodeContext, UserAnswer> answerHandler)`
  - `WorkflowGraph.addActionNode(String id, Consumer<WorkflowNodeContext> action)`
  - `WorkflowNodeContext.businessData()`, `WorkflowNodeContext.toolContext()`, `WorkflowNodeContext.pendingQuestion()`, `WorkflowNodeContext.stopCode()`, `WorkflowNodeContext.isStopped()`

> Note: Since Task 3 and Task 4 live in the same `backend/runtime` module and share `RunState`, `ReactAgent`, `ToolBatchExecutor`, and `ConversationStore`, we implement Task 3 and Task 4 cleanly before running the `backend/runtime` test suite so `backend/runtime` compiles atomically without temporary shims.

- [ ] **Step 1: Create top-level `WorkflowNode`, `WorkflowAgentNode`, `WorkflowHumanNode`, `WorkflowActionNode`**

Create the 4 independent top-level files in `backend/runtime/src/main/java/com/dataagent/runtime/workflow/` (no inner classes, no `var`).

- [ ] **Step 2: Refactor `WorkflowNodeContext` and `WorkflowGraph`**

1. `WorkflowNodeContext`:
   - Holds `RunExecution runExecution`, `WorkflowSnapshot snapshot`, `String stopCode`.
   - Exposes `businessData()`, `toolContext()`, `stopCode()`, `isStopped()` (`stopCode != null`).
   - Package-private `renderInstruction(String template)` renders `{field}` placeholders from `businessData()`.
2. `WorkflowGraph`:
   - Holds `Map<String, WorkflowNode> nodes` and `Map<String, Function<WorkflowNodeContext, String>> edges`.
   - Implements `addAgentNode(...)` (two overloads), `addHumanNode(...)`, `addActionNode(...)`, `addEdge(...)`, `addConditionEdge(...)`.
   - `step(WorkflowSnapshot snapshot, RunExecution runExecution)` dispatches cleanly on `WorkflowNode` sealed types with zero exceptions for normal pause control flow:
     - `WorkflowActionNode`: runs `action.accept(context)`, computes `next(nodeId, context)`, returns `snapshot.nextNode(next, context.businessData())`.
     - `WorkflowHumanNode`: if `snapshot.directQuestion() == null`, invokes `questionFactory.apply(context)` and returns `context.snapshot().withDirectQuestion(question)` (pausing!); else validates `snapshot.answer() != null` and `directQuestion.accepts(...)`, invokes `answerHandler.accept(context, answer)`, computes `next(nodeId, context)`, returns `snapshot.nextNode(next, context.businessData())`.
     - `WorkflowAgentNode`: runs `stepAgent(agentNode, context)`:
       - First entry (`activeAgentName == null`): renders instruction, initializes `state` with `[SystemMessage, UserMessage]`, runs `agent.run(runExecution, state, null, null)`.
       - Resume entry (`activeAgentName != null`): verifies `activeAgentName.equals(agent.agentName())` and `snapshot.answer() != null`, runs `agent.run(runExecution, state, snapshot.answer(), null)`.
       - If `state.getPendingToolBatch() != null`: returns `context.snapshot().withAgent(agent.agentName(), state)` (pausing!).
       - Otherwise: if `state.getStopCode() != null`, sets `context.markStopped(state.getStopCode())`; else puts `state.lastAssistant().getText()` into `businessData` under `outputKey` and runs `afterComplete` if non-null; computes `next(nodeId, context)` and returns `snapshot.nextNode(next, context.businessData())`.

- [ ] **Step 3: Refactor `WorkflowRunner.drive(...)` to defer pause commit**

In `WorkflowRunner.java`:
- When `next.pendingQuestion() != null`, call `runState.recordWorkflowPause(new WorkflowPauseCommit(current, next))` instead of `store.pauseWorkflow(...)`, and return `WorkflowExecutionResult.paused(next.instanceId(), next.pendingQuestion())`.
- Keep `store.advanceWorkflow(...)` (for intermediate nodes) and `store.completeWorkflow(...)` (when `WorkflowGraph.END.equals(next.nodeId())`) unchanged, clearing `claimedWorkflow` on advance/complete.

---

## Task 4: Runtime Core Decoupling, Sub-Agent View Consistency & Atomic Finish (`backend/runtime`)

**Files:**
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/persistence/ConversationStore.java`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/agent/RunState.java`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/agent/RunPersistence.java`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/agent/ChatRuntime.java`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/agent/ReactAgent.java`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/interceptor/ToolInterceptor.java`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/toolexecutor/ToolExecutor.java`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/toolexecutor/ToolBatchExecutor.java`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/helper/ConversationTranscript.java`
- Test: `backend/runtime/src/test/java/com/dataagent/runtime/agent/RecordingConversationStore.java`
- Test: `backend/runtime/src/test/java/com/dataagent/runtime/agent/ChatRuntimeTest.java`
- Test: `backend/runtime/src/test/java/com/dataagent/runtime/agent/AgentExtensionsTest.java`
- Test: `backend/runtime/src/test/java/com/dataagent/runtime/agent/MemoryBatchTest.java`
- Test: `backend/runtime/src/test/java/com/dataagent/runtime/agent/RunStateTest.java`
- Test: `backend/runtime/src/test/java/com/dataagent/runtime/agent/RunPersistenceTest.java`
- Test: `backend/runtime/src/test/java/com/dataagent/runtime/workflow/WorkflowNodeContextTest.java`

**Interfaces:**
- Produces:
  - `ConversationStore.finishCompleted(AccountIdentity identity, String runId, int messageSequence, int modelIteration, AgentState state, AssistantMessage answer, WorkflowPauseCommit workflowPause)` (and `pauseWorkflow` removed)
  - `ToolInterceptor.interceptToolCall(AgentState state, ToolCall call, ToolContext toolContext, Function<ToolCall, ToolExecutionResult> next)`
  - `RunState.recordWorkflowPause(WorkflowPauseCommit)`, `RunState.pendingWorkflowPause()`, `RunState.stopBatch(BatchStopSignal)`, `RunState.batchStop()`, `RunState.rootToolsDisabled()`

- [ ] **Step 1: Update `ConversationStore`, `RunState`, `RunPersistence`, `ChatRuntime`**

1. `ConversationStore.java`: remove `pauseWorkflow(...)`; add `WorkflowPauseCommit workflowPause` parameter to `finishCompleted(...)`.
2. `RunState.java`:
   - Replace `odsStopped` / `stopForOds()` with `BatchStopSignal batchStop`, `stopBatch(BatchStopSignal signal)`, `batchStop()`, `rootToolsDisabled()`.
   - Add `WorkflowPauseCommit pendingWorkflowPause`, `recordWorkflowPause(WorkflowPauseCommit pause)`, `pendingWorkflowPause()`.
3. `RunPersistence.java`: pass `state.pendingWorkflowPause()` to `store.finishCompleted(...)`.
4. `ChatRuntime.java`: `finishCompleted` commits paused workflow atomically; on `ToolScopeChangedException` with `claimedWorkflow != null`, `rejectWorkflowResume` still returns the workflow to `WAITING`.

- [ ] **Step 2: Update `ToolInterceptor`, `ToolExecutor`, `ReactAgent`, `ToolBatchExecutor`, `ConversationTranscript`**

1. `ToolInterceptor.java`: add `ToolContext toolContext` parameter.
2. `ToolExecutor.java`: pass `toolContext` into `interceptor.interceptToolCall(state, request, toolContext, next)`; handle `StopBatchResult` preserving original `call.id()` and `call.name()` on its `receipt` just like `ToolReceiptResult`.
3. `ReactAgent.java`:
   - `resolveTools()` removes `boolean inWorkflow` and `MemoryTool.isWrite` check.
   - `forNode(String name, String... excludedTools)` excludes `StartWorkflowTool.NAME`, `MemoryTool.isWrite(toolName)`, and `excluded`.
   - `react(...)` loop condition becomes `state.getPendingToolBatch() == null && state.getStopCode() == null`; root tool disabling becomes `root && runState.rootToolsDisabled() ? Map.of() : tools`.
4. `ToolBatchExecutor.java`:
   - Remove `OdsQueryTool` import, `lostOdsSource`, `"dbt-modeling"`, `"odsStopCode"`, and `deniedWorkflowWrite` hardcoding.
   - In `execute`: validate call `id`, `type`, uniqueness only (do NOT `Assert.isTrue(allowed.contains(call.name()))`).
   - In `execute`: when `runState.inWorkflow()` is `true`, strip reasoning/text parts and persist `AssistantMessage.builder().toolCalls(reply.getToolCalls()).build()` via `appendAssistant`, keeping full `reply` in `state` untouched.
   - In `executeRemaining`:
     - Set `AgentTool.MODEL_ITERATION` to `runState.modelIteration()` (fixing the `agentIteration` mismatch).
     - When `runState.inWorkflow()`, put `AgentTool.WORKFLOW_NAME` -> `runState.workflow().workflowName()` in `ToolContext`.
     - If `runState.batchStop() != null`, emit `TOOL_SKIPPED` with `runState.batchStop().skipReason()`.
     - Handle `StopBatchResult stop`: persist & publish `stop.receipt()`, add to `receipts`, set `state.setStopCode(stop.signal().stopCode())` and `runState.stopBatch(stop.signal())`.
   - In `invoke(ToolCall call, List<String> allowed, ToolContext invocation)`:
     - If `!allowed.contains(call.name())`: return `ToolReceiptResult` with `isError = true` (if `runExecution.state().inWorkflow() && MemoryTool.isWrite(call.name())` return `"Error: 工作流只能查询长期记忆"`, else return `"Error: 工具未提供或无权调用：" + call.name()`).
     - Wait: keep `MemoryTool` check out of `ToolBatchExecutor`? Even cleaner: in `ToolBatchExecutor`, ANY unauthorized tool returns `"Error: 工具未提供或无权调用：" + call.name()`! Check `MemoryBatchTest`: if we update `MemoryBatchTest` assertion to check `receipt.isError()` and `"工具未提供或无权调用：memory_upsert"` / `"memory_delete"`, then `ToolBatchExecutor` has **ZERO** `MemoryTool` imports too! Let's check: yes, `ToolBatchExecutor` will have zero imports from `com.dataagent.tool.memory` AND zero imports from `com.dataagent.tool.ods`!
5. `ConversationTranscript.java`: copy `stopCode` in `copyState` if set.

- [ ] **Step 3: Update and expand all `backend/runtime` tests**

Update `RecordingConversationStore`, `WorkflowNodeContextTest`, `RunStateTest`, `RunPersistenceTest`, `AgentExtensionsTest`, `MemoryBatchTest`, `ChatRuntimeTest`:
- `RecordingConversationStore`: remove `pauseWorkflow`, handle `WorkflowPauseCommit` inside `finishCompleted`, also record assistant messages written to `appendAssistant` so we can assert sub-agent reasoning/text stripping!
- `ChatRuntimeTest`:
  - Replace ODS-specific `simulateOdsBatch` / `parentAfterMissingOds` with generic `StopBatchResult` + `BatchStopSignal` tests verifying trailing batch skip, parent batch skip, root tool disabling, and clean `businessData`.
  - Add test `subAgentAssistantMessagePersistsOnlyToolCallsWithoutReasoningOrText` verifying live SSE and persisted `appendAssistant` strip sub-agent reasoning & text while sub-agent internal `AgentState` keeps them.
  - Add test `toolContextReceivesRunModelIterationInsteadOfAgentIteration` verifying `AgentTool.MODEL_ITERATION` equals `runState.modelIteration()`.
  - Update `rejectsTheWholeBatchBeforeWritingOrExecutingAnyCall` -> `unlistedToolReturnsErrorReceiptWithoutExecutingAndBatchContinues`.
  - Update workflow tests to use `addAgentNode`, `addHumanNode`, `addActionNode` (no `WorkflowPausedException`, no `activeVisitId`).
- `AgentExtensionsTest`:
  - Update `ToolInterceptor` lambdas to 4 arguments `(state, call, toolContext, next)`.
  - Update `toolScopeIsEnforcedAfterInterceptionAndErrorsUnwindInReverse` into two clear tests: `interceptorScopedOutToolReturnsErrorReceiptWithoutExecution` and `errorUnwindsHooksInReverseOrder`.
- `MemoryBatchTest`:
  - Update workflow graph registration to `addAgentNode`, assert excluded memory write tools return `isError = true` with `"工具未提供或无权调用："` and never write.
- `WorkflowNodeContextTest`:
  - Rewrite tests for `addActionNode`, `addHumanNode` (pause -> resume -> strict options), `addAgentNode` (revisit resets `nodeVisitId` & `agentIteration`, stopped node does not write `outputKey`).

- [ ] **Step 4: Run `backend/runtime` tests**

Run: `.\mvnw.cmd test -pl backend/runtime`
Expected: `BUILD SUCCESS`, all tests in `backend/runtime` pass.

---

## Task 5: App Layer Integration (`PostgresConversationStore`, `DbtOdsStopInterceptor`, `DbtModelingWorkflow`) & Full Verification

**Files:**
- Create: `backend/app/src/main/java/com/dataagent/app/workflow/DbtOdsStopInterceptor.java`
- Modify: `backend/app/src/main/java/com/dataagent/app/PostgresConversationStore.java`
- Modify: `backend/app/src/main/java/com/dataagent/app/workflow/DbtModelingWorkflow.java`
- Create: `backend/app/src/test/java/com/dataagent/app/workflow/DbtOdsStopInterceptorTest.java`
- Create: `backend/app/src/test/java/com/dataagent/app/workflow/DbtModelingWorkflowTest.java`
- Modify: `backend/app/src/test/java/com/dataagent/app/PostgresConversationStoreContractTest.java`
- Modify: `backend/app/src/test/java/com/dataagent/app/persistence/PersistenceNamingIntegrationTest.java`

**Interfaces:**
- Consumes: `WorkflowPauseCommit`, `StopBatchResult`, `BatchStopSignal`, `ToolInterceptor` (4 args), `WorkflowGraph.addAgentNode`/`addHumanNode`/`addActionNode`, `ChatCheckpointPersistenceService` single-row upsert
- Produces:
  - `DbtOdsStopInterceptor` (`@Component` implementing `ToolInterceptor`)
  - `PostgresConversationStore.finishCompleted(..., WorkflowPauseCommit)` (single atomic transaction)
  - `PostgresConversationStore.getConversationHistoryView(...)` with `@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)`
  - `DbtModelingWorkflow` with nodes `spec`, `plan`, `draft`, `review`, `commit`, `confirmCommit`, `lookupCommit`

- [ ] **Step 1: Write failing unit tests for `DbtOdsStopInterceptor` and `DbtModelingWorkflow`**

1. `DbtOdsStopInterceptorTest.java`:
   - `wrapsOdsSourceErrorsIntoStopBatchResultInsideDbtWorkflow` (tests both `ODS_SOURCE_REQUIRED` and `ODS_SOURCE_INVALID`)
   - `passesThroughOrdinaryOdsSqlErrorsAndCallsOutsideDbtWorkflow`
2. `DbtModelingWorkflowTest.java`:
   - `reviewHumanNodePausesWithDiffAndRoutesCommitReviseChangeSpecKeepDraft`
   - `unknownCommitRoutesToConfirmCommitAndLookupCommitLoopUntilConfirmed`
   - `odsStopInSpecPlanOrDraftRoutesDirectlyToEndWithActionableResult`

- [ ] **Step 2: Implement `DbtOdsStopInterceptor`, update `PostgresConversationStore` & `DbtModelingWorkflow`**

1. Create `DbtOdsStopInterceptor.java` (`@Component`, `implements ToolInterceptor`):
   - Delegates `ToolExecutionResult result = next.apply(call);`
   - Checks `DbtModelingWorkflow.NAME.equals(toolContext.getContext().get(AgentTool.WORKFLOW_NAME))`, `OdsQueryTool.NAME.equals(call.name())`, `result instanceof ToolReceiptResult received`, `received.receipt().isError()`, `code` in `{"ODS_SOURCE_REQUIRED", "ODS_SOURCE_INVALID"}`.
   - Returns `new StopBatchResult(received.receipt(), new BatchStopSignal(code, "ODS 来源不可用，本批后续操作已跳过", true))`.
2. Update `PostgresConversationStore.java`:
   - Remove `pauseWorkflow(...)`.
   - Update `finishCompleted(..., WorkflowPauseCommit workflowPause)` to commit `workflowStore.finish(...)` (when `workflowPause != null`), `appendAssistantMessage`, `checkpoints.put`, and `finishRun(COMPLETED)` inside the same `@Transactional` method.
   - Change `getConversationHistoryView` to `@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)`.
   - Simplify `interruptActive()` to call `workflowStore.interruptActive()` and `chatRunPersistenceService.interruptActive(...)` (remove orphan `WAITING` scanning).
3. Update `DbtModelingWorkflow.java`:
   - Configure `spec`, `plan`, `draft` with `addAgentNode(...)` (passing cleanup callback for `feedback`/`reviewAction`).
   - Configure `review` with `addHumanNode("review", this::buildReviewQuestion, this::handleReviewAnswer)` (eliminating `if (pendingQuestion == null)` replay checks).
   - Split `commit` into:
     - `addActionNode("commit", this::commit)`
     - `addHumanNode("confirmCommit", this::buildLookupQuestion, (context, answer) -> {})`
     - `addActionNode("lookupCommit", this::lookupCommit)`
     - Condition edges: `commit` -> `UNKNOWN ? "confirmCommit" : END`; `confirmCommit` -> `"lookupCommit"`; `lookupCommit` -> `UNKNOWN ? "confirmCommit" : END`.
   - Update `nextAfterOds(WorkflowNodeContext context, String next)` to use `context.isStopped()` and `context.stopCode()`.

- [ ] **Step 3: Update `PostgresConversationStoreContractTest` and `PersistenceNamingIntegrationTest`**

1. `PostgresConversationStoreContractTest.java`:
   - Assert `WorkflowInstanceStore.INCOMPLETE_TARGET_STATUSES` equals `List.of("RUNNING")` (no `WAITING`, no `COMPLETED`).
   - Assert `ConversationStore` no longer declares `pauseWorkflow`.
   - Assert `PostgresConversationStore.getConversationHistoryView` uses `Isolation.REPEATABLE_READ`.
2. `PersistenceNamingIntegrationTest.java`:
   - Update all calls to `finishCompleted(..., workflowPause)` and remove `store.pauseWorkflow(...)`.
   - Remove obsolete orphan-pause test (`interruptsOnlyOrphans`) or adapt it to verify `interruptActive` interrupts `RUNNING` workflows while preserving atomically committed `WAITING` workflows.
   - Update `oldColumnsAndSoftDeleteRemainUsable` to verify single-row `chat_checkpoint` upsert + soft-delete cascade.
   - Make sure `PersistenceNamingIntegrationTest` compiles cleanly with zero errors!

- [ ] **Step 4: Run full Maven test suite across all modules + verify `AGENTS.md` compliance**

1. Run: `.\mvnw.cmd test`
   Expected: `BUILD SUCCESS`, 0 failures, 0 errors across `model`, `sandbox`, `persistence`, `tool`, `runtime`, `app`.
2. Audit all changed & newly added Java files for `AGENTS.md` rules:
   - No `var` declarations;
   - No inner classes (except Builder);
   - Pure data models in `model` module;
   - Existing uncommitted working tree changes (`MemoryTagsHook`, `V35`, etc.) untouched.
