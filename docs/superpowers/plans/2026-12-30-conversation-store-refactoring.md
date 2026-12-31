# 会话与运行期持久化存储拆分及语义化重构 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 在不改变任何数据库表结构、锁顺序、跨表事务边界与 HTTP/SSE 外部行为的前提下，将臃肿的 `PostgresConversationStore` 与 `ConversationStore` 按职责拆分为 `ConversationSessionService`、`ConversationHistoryQueryService` 与 `PostgresRunExecutionStore`（实现 `RunExecutionStore`），让所有类名与方法签名直白体现内部数据处理逻辑。

**Architecture:** 在 `model` 模块新增纯数据游标 `RunMessageCursor`，在 `ChatSessionEntity` 上提供 `toSummary()`；`runtime` 模块用语义化接口 `RunExecutionStore` 替代 `ConversationStore`，把可空 `workflowPause` 分支拆为 `completeRunWithCheckpoint` 与 `pauseWorkflowAndCompleteRunWithCheckpoint`；`app` 模块基于最新 `AgentLoopState.activeWorkflow` 快照链表与 `chat_checkpoint.workflow_instance_id` 外键指针模型，在 `com.dataagent.app.conversation` 包下按“会话生命周期与轮次受理 / 只读 `REPEATABLE_READ` 历史视图查询 / 活跃 Run 执行持久化”拆为三个独立 `@Service` 并彻底删除旧类型。

**Tech Stack:** Java 17+, Spring Boot 4 / Spring AI 2.1, MyBatis-Plus, JUnit 5, Maven multi-module (`model`, `persistence`, `runtime`, `app`).

**Spec:** `docs/superpowers/specs/2026-12-30-conversation-store-refactoring-design.md`

## Global Constraints

- 禁止防御性编程；一定要直白清楚表达业务目的和逻辑。
- 禁止使用 `var` 来声明 Java 变量（生产代码和测试代码均遵守）。
- 禁止内部类（Builder 除外）：所有新增类型必须定义为独立文件中的顶层类型，不得使用成员内部类、局部类、匿名类或嵌套的 `record`、`enum`、`interface`；生产代码和测试代码均遵守此规则。
- 除数据库 Entity 外，纯数据、无业务逻辑的类统一放在 `model` module 中（`com.dataagent.model.persistence`）；数据库 Entity 保留在 `persistence` module 的 `com.dataagent.persistence.entity`；包含业务逻辑或具体实现的类型放在承担该职责的 module 和对应业务 package 中。
- 严禁破坏单方法跨表原子事务边界（不在大模型/工具调用期间持锁；`acceptChatTurn` 与 `deleteIdleConversation` 保持“先锁账号、再锁会话”的加锁顺序；`findConversationHistoryView` 保持 `@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)` 并使用无锁 `findWaiting`）。
- 彻底删除 `PostgresConversationStore` 与 `ConversationStore`，不保留转发门面类。

## Review Focus

1. **调用 `pauseWorkflowAndCompleteRunWithCheckpoint` 时传入 `workflowPause == null` 或 `workflowPause.next().pendingQuestion() == null`**：必须在触碰数据库前立即抛出 `IllegalArgumentException("工作流尚未到达等待点")`，防止将无待答问题的工作流误写为永久 `WAITING` 状态；正常暂停时必须接收 `WorkflowSnapshot saved = workflowStore.finish(...)` 并执行 `checkpoint.setActiveWorkflow(saved)` 以确保 `chat_checkpoint.workflow_instance_id` 外键列正确落库（由 Task 3 `ConversationPersistenceContractTest` 与 `PersistenceNamingIntegrationTest` 覆盖）。
2. **调用 `abortRunWithoutCheckpoint` 时传入 `ConversationRunStatus.RUNNING` 或 `ConversationRunStatus.COMPLETED`（以及 `completeWorkflowAndRecordNodeEvent` 传入非 `END` 节点或仍带 `pendingQuestion` 快照）**：必须立即抛出 `IllegalArgumentException`，绝不允许通过异常收尾通道将 Run 置为 `COMPLETED` 从而绕过断点落库（由 Task 3 `ConversationPersistenceContractTest` 覆盖）。
3. **断点外键 `workflow_instance_id` 指向了工作流但对应的 `WAITING` 工作流已不存在或实例 ID 不匹配时用户发起新提问**：`WorkflowPauseSupport.closeExpiredWorkflowPause` 必须深拷贝原 `AgentLoopState`（不污染入参引用），移除挂起的 `startWorkFlow` 之后的尾部工具调用，保留已完成前缀回执并追加 `"工作流暂停点已失效，无法恢复"` 回执，最后同时清空 `pendingToolBatch` 与 `activeWorkflow`（由 Task 3 `ConversationPersistenceContractTest` 覆盖）。
4. **只读历史视图组装时遇到 `latestCheckpoint` 带有 `awaitingToolResult` 挂起批次与 `linkedWorkflowId`，但 `waitingWorkflow` 为 `null` 或 `instanceId` 不匹配**：不挂接 `activeWorkflow` 时 `latestCheckpoint.pendingQuestion()` 返回 `null`，`ConversationHistoryView` 中的 `pendingToolCallId` 与 `pendingToolOriginRunId` 也必须一并为 `null`，不得因 `pendingBatch != null` 而泄漏过期工具调用定位信息（由 Task 3 `ConversationPersistenceContractTest` 覆盖）。
5. **运行线程已带有中断标记（`Thread.currentThread().isInterrupted()`）时执行 `RunPersistence.recordToolReceipt` 或 `RunPersistence.abortRunWithoutCheckpoint`（含底层存储抛异常分支）**：写入期间必须临时清除中断标记避免 JDBC 操作被线程中断打断，退出时无论成功或异常都必须恢复线程中断标记（由 Task 2 `RunPersistenceTest` 覆盖）。

---

### Task 1: Model 与 Persistence 模块 — 新增运行期消息游标与会话摘要转换

**Files:**
- Create: `backend/model/src/main/java/com/dataagent/model/persistence/RunMessageCursor.java`
- Modify: `backend/persistence/src/main/java/com/dataagent/persistence/entity/ChatSessionEntity.java:1-31`
- Modify: `backend/persistence/src/main/java/com/dataagent/persistence/service/ChatSessionPersistenceService.java:15`
- Test: `backend/model/src/test/java/com/dataagent/model/persistence/RunMessageCursorTest.java`
- Test: `backend/persistence/src/test/java/com/dataagent/persistence/entity/ChatSessionEntityTest.java`

**Interfaces:**
- Consumes: `AccountIdentity`, `ConversationSummary`, `GitRepositoryBranch`.
- Produces:
  - `com.dataagent.model.persistence.RunMessageCursor`:
    `public record RunMessageCursor(AccountIdentity identity, String runId, int messageSequence, int modelIteration)`
  - `com.dataagent.persistence.entity.ChatSessionEntity`:
    `public ConversationSummary toSummary()` -> `new ConversationSummary(sessionId, title, getUpdatedAt(), gitSelection())`

- [ ] **Step 1: 编写 `RunMessageCursorTest` 与 `ChatSessionEntityTest` 失败测试**

在 `backend/model/src/test/java/com/dataagent/model/persistence/RunMessageCursorTest.java` 创建测试：

```java
package com.dataagent.model.persistence;

import com.dataagent.model.account.AccountIdentity;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class RunMessageCursorTest {

    @Test
    void holdsRunOwnershipAndMessagePosition() {
        AccountIdentity identity = new AccountIdentity(UUID.randomUUID());
        RunMessageCursor cursor = new RunMessageCursor(identity, "run-1", 3, 2);
        assertEquals(identity, cursor.identity());
        assertEquals("run-1", cursor.runId());
        assertEquals(3, cursor.messageSequence());
        assertEquals(2, cursor.modelIteration());
    }
}
```

在 `backend/persistence/src/test/java/com/dataagent/persistence/entity/ChatSessionEntityTest.java` 创建测试：

```java
package com.dataagent.persistence.entity;

import com.dataagent.model.git.GitRepositoryBranch;
import com.dataagent.model.persistence.ConversationSummary;
import java.time.Instant;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class ChatSessionEntityTest {

    @Test
    void toSummaryMapsFieldsWithAndWithoutGitSelection() {
        Instant updatedAt = Instant.parse("2026-12-30T12:00:00Z");
        ChatSessionEntity session = new ChatSessionEntity();
        session.setSessionId("s-1");
        session.setTitle("GMV 口径");
        session.setUpdatedAt(updatedAt);

        ConversationSummary unboundSummary = session.toSummary();
        assertEquals("s-1", unboundSummary.getSessionId());
        assertEquals("GMV 口径", unboundSummary.getTitle());
        assertEquals(updatedAt, unboundSummary.getUpdatedAt());
        assertNull(unboundSummary.getGitBranch());

        session.setGitRepository("org/repo");
        session.setGitBranch("feat/gmv");
        assertEquals(new GitRepositoryBranch("org/repo", "feat/gmv"), session.toSummary().getGitBranch());
    }
}
```

- [ ] **Step 2: 运行 `model` 与 `persistence` 测试确认编译失败**

Run: `./mvnw -pl backend/model,backend/persistence test -Dtest=RunMessageCursorTest,ChatSessionEntityTest`
Expected: FAIL（找不到 `RunMessageCursor` 及 `ChatSessionEntity.toSummary()`）。

- [ ] **Step 3: 实现 `RunMessageCursor` 与 `ChatSessionEntity.toSummary()`**

按 **Interfaces** 定义创建 `RunMessageCursor.java`，在 `ChatSessionEntity.java` 中新增 `toSummary()`，并将 `ChatSessionPersistenceService.java` 顶部类注释中的 `PostgresConversationStore` 更新为 `应用层会话服务`。

- [ ] **Step 4: 运行 `model` 与 `persistence` 模块全量单元测试确认通过**

Run: `./mvnw -pl backend/model,backend/persistence test`
Expected: BUILD SUCCESS，所有测试 PASS。

- [ ] **Step 5: 提交 Task 1**

```bash
git add backend/model backend/persistence
git commit -m "feat(model,persistence): 新增运行期消息游标与会话摘要转换方法"
```

---

### Task 2: Runtime 模块 — 用语义化 `RunExecutionStore` 替换 `ConversationStore` 并拆分终态分支

**Files:**
- Create: `backend/runtime/src/main/java/com/dataagent/runtime/persistence/RunExecutionStore.java`
- Delete: `backend/runtime/src/main/java/com/dataagent/runtime/persistence/ConversationStore.java`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/agent/RunPersistence.java:1-77`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/agent/RunExecution.java:1-35`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/agent/ChatRuntime.java:1-142`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/workflow/WorkflowRunner.java:1-93`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/toolexecutor/ToolBatchExecutor.java:58-66,158-165`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/workflow/WorkflowNodeContext.java:52-79`
- Create: `backend/runtime/src/test/java/com/dataagent/runtime/agent/RecordingRunExecutionStore.java`
- Delete: `backend/runtime/src/test/java/com/dataagent/runtime/agent/RecordingConversationStore.java`
- Modify: `backend/runtime/src/test/java/com/dataagent/runtime/agent/RunPersistenceTest.java`
- Modify: `backend/runtime/src/test/java/com/dataagent/runtime/agent/ChatRuntimeTest.java`
- Modify: `backend/runtime/src/test/java/com/dataagent/runtime/agent/AgentExtensionsTest.java`
- Modify: `backend/runtime/src/test/java/com/dataagent/runtime/agent/MemoryBatchTest.java`
- Modify: `backend/runtime/src/test/java/com/dataagent/runtime/prompt/ConversationSummarizerTest.java`

**Interfaces:**
- Consumes: `RunMessageCursor` from Task 1.
- Produces:
  - `com.dataagent.runtime.persistence.RunExecutionStore`:
    - `void startWorkflowAndRecordRunningNode(AccountIdentity identity, String sessionId, String runId, WorkflowSnapshot snapshot)`
    - `WorkflowSnapshot advanceWorkflowAndRecordNodeEvents(AccountIdentity identity, String runId, WorkflowSnapshot current, WorkflowSnapshot next, WorkflowNodeProgress completedNode)`
    - `void completeWorkflowAndRecordNodeEvent(AccountIdentity identity, String runId, WorkflowSnapshot current, WorkflowSnapshot next, WorkflowNodeProgress completedNode)`
    - `void recordCompressionEvent(AccountIdentity identity, String runId, int modelIteration, ContextCompression compression)`
    - `void recordAssistantToolRequest(RunMessageCursor cursor, AssistantMessage message)`
    - `void recordToolResultReceipt(RunMessageCursor cursor, int originAssistantSequence, ToolResultPart receipt, long durationMs)`
    - `void completeRunWithCheckpoint(RunMessageCursor cursor, AgentLoopState checkpoint, AssistantMessage visibleReply)`
    - `void pauseWorkflowAndCompleteRunWithCheckpoint(RunMessageCursor cursor, AgentLoopState checkpoint, AssistantMessage visibleReply, WorkflowPauseCommit workflowPause)`
    - `void abortRunWithoutCheckpoint(RunMessageCursor cursor, ConversationRunStatus terminalStatus, String statusNote, AssistantMessage partialReply)`
  - `com.dataagent.runtime.agent.RunPersistence`:
    - `public RunPersistence(RunExecutionStore store, RunContext context, RunProgress progress)`
    - `void recordCompression(int iteration, ContextCompression compression)`
    - `public void recordAssistantToolRequest(AssistantMessage message)`
    - `public void recordToolReceipt(ToolBatchOrigin origin, ToolResultPart receipt, long durationMs)`
    - `public ToolResultPart located(String runId, ToolResultPart receipt, ToolBatchOrigin origin)`
    - `void completeRunWithCheckpoint(AgentLoopState chatState, AssistantMessage visibleReply)`
    - `void pauseWorkflowAndCompleteRunWithCheckpoint(AgentLoopState chatState, AssistantMessage visibleReply, WorkflowPauseCommit workflowPause)`
    - `void abortRunWithoutCheckpoint(ConversationRunStatus terminalStatus, String statusNote)`
  - `com.dataagent.runtime.agent.RunExecution`:
    - `public RunExecution(RunContext runContext, Consumer<AgentEvent> events, RunExecutionStore store)`
  - `com.dataagent.runtime.agent.ChatRuntime`:
    - 构造注入 `RunExecutionStore store`；保留现有 `executeTurn` 与带 `sameRunOrigin` 的 `visibleReply(runExecution, chatState, question)`；`finishTurn` 按 `pause == null` 显式分支调用 `completeRunWithCheckpoint` 或 `pauseWorkflowAndCompleteRunWithCheckpoint`（并在 `pause != null` 分支内发出 `endActiveNode(WorkflowNodeStatus.WAITING, null)`）；`catch` 分支调用 `abortRunWithoutCheckpoint`；`pendingToolCallId` 调用 `pending.pausedToolCall(state.lastAssistant()).id()`。
  - `com.dataagent.runtime.workflow.WorkflowRunner`:
    - `public WorkflowRunner(RunExecutionStore store, List<WorkflowGraph> graphs)`，保留所有 `chatState.setActiveWorkflow(...)` 推进逻辑，将存储调用切换为 `startWorkflowAndRecordRunningNode`、`advanceWorkflowAndRecordNodeEvents`、`completeWorkflowAndRecordNodeEvent`。

- [ ] **Step 1: 更新 `RunPersistenceTest` 及 `runtime` 测试替身为 `RecordingRunExecutionStore`**

删除 `RecordingConversationStore.java`，创建 `RecordingRunExecutionStore.java` 实现 `RunExecutionStore`（保留最新主干的 `restoreChat()`、`claimWaitingChat()`、`ConversationTranscript.copyState(state)`、所有字段与 `writes` 字符串记录格式；在 `pauseWorkflowAndCompleteRunWithCheckpoint` 中先写 `"wf-pause/" + workflowPause.next().instanceId()`、更新 `workflow = copySnapshot(workflowPause.next()).withVersion(workflowPause.current().instanceVersion() + 1)`、`checkpoint.setActiveWorkflow(workflow)`、`workflowStatus = "WAITING"`，再委托 `completeRunWithCheckpoint`），同步把 `ChatRuntimeTest`、`AgentExtensionsTest`、`MemoryBatchTest`、`ConversationSummarizerTest` 中的 `RecordingConversationStore` 引用替换为 `RecordingRunExecutionStore`。

在 `RunPersistenceTest.java` 中切换至新方法名，补充工作流暂停终态提交以及写入抛异常时仍恢复线程中断标记的断言：

```java
    @Test
    void writesAssistantToolNormalCompletionWorkflowPauseAndAbortWithoutMutatingProgress() {
        RecordingRunExecutionStore store = new RecordingRunExecutionStore();
        RunPersistence persistence = new RunPersistence(store, context, progress);
        progress.advanceMessageSequence();
        progress.nextModelCall();
        progress.appendPartialText("部分");
        AssistantMessage answer = new AssistantMessage("答案");
        persistence.recordAssistantToolRequest(answer);
        persistence.recordToolReceipt(origin, receipt, 3);
        persistence.completeRunWithCheckpoint(chatState, answer);
        assertEquals(List.of("assistant/2/1", "c1/2/1/r1/5", "finish/2/1"), store.writes);
        assertSame(answer, store.answer);
        assertEquals(ConversationRunStatus.COMPLETED, store.status);

        WorkflowSnapshot current = WorkflowSnapshot.start("demo", 1, "ask", Map.of());
        WorkflowSnapshot paused = current.withHumanQuestion(new PendingQuestion("q1", "确认？", List.of()), Map.of());
        persistence.pauseWorkflowAndCompleteRunWithCheckpoint(chatState, answer, new WorkflowPauseCommit(current, paused));
        assertEquals("WAITING", store.workflowStatus);
        assertEquals(1L, chatState.getActiveWorkflow().instanceVersion());
        assertEquals(List.of("assistant/2/1", "c1/2/1/r1/5", "finish/2/1",
                "wf-pause/" + paused.instanceId(), "finish/2/1"), store.writes);

        persistence.abortRunWithoutCheckpoint(ConversationRunStatus.FAILED, "失败");
        assertEquals(ConversationRunStatus.FAILED, store.status);
        assertEquals("部分", store.answer.getText());
        assertEquals(2, progress.nextMessageSequence());
        assertEquals("部分", progress.partialAssistantMessage().getText());
        assertDoesNotThrow(() -> new RunPersistence(null, context, progress));
    }

    @Test
    void recordToolReceiptAndAbortRunWithoutCheckpointRunUninterruptiblyAndRestoreInterruptFlagEvenOnFailure() {
        RecordingRunExecutionStore store = new RecordingRunExecutionStore();
        RunPersistence persistence = new RunPersistence(store, context, progress);
        try {
            Thread.currentThread().interrupt();
            persistence.recordToolReceipt(origin, receipt, 0);
            assertTrue(Thread.currentThread().isInterrupted());
            persistence.abortRunWithoutCheckpoint(ConversationRunStatus.FAILED, "失败");
            assertTrue(Thread.currentThread().isInterrupted());
            store.failOnReceipt = true;
            assertThrows(IllegalStateException.class, () -> persistence.recordToolReceipt(origin, receipt, 0));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        assertFalse(store.interruptedDuringReceipt);
        assertFalse(store.interruptedDuringIncomplete);
        assertEquals(List.of("c1/1/0/r1/5"), store.writes);
        assertEquals(ConversationRunStatus.FAILED, store.status);
    }
```

- [ ] **Step 2: 运行 `runtime` 测试确认编译失败**

Run: `./mvnw -pl backend/runtime -am test -Dtest=RunPersistenceTest`
Expected: FAIL（`RunExecutionStore` 及 `RunPersistence` 新方法尚未创建）。

- [ ] **Step 3: 实现 `RunExecutionStore` 并更新 `runtime` 模块全部调用方**

创建 `RunExecutionStore.java`，删除 `ConversationStore.java`；按 **Interfaces** 更新 `RunPersistence.java`、`RunExecution.java`、`ChatRuntime.java`、`WorkflowRunner.java`，并将 `ToolBatchExecutor.java` 与 `WorkflowNodeContext.java` 中的 `appendAssistant` / `appendTool` 改为 `recordAssistantToolRequest` / `recordToolReceipt`。

- [ ] **Step 4: 运行 `runtime` 模块全量测试确认通过**

Run: `./mvnw -pl backend/runtime -am test`
Expected: BUILD SUCCESS，`RunPersistenceTest`、`ChatRuntimeTest`、`AgentExtensionsTest`、`MemoryBatchTest`、`ConversationSummarizerTest` 全部 PASS。

- [ ] **Step 5: 提交 Task 2**

```bash
git add backend/runtime
git commit -m "refactor(runtime): 用语义化 RunExecutionStore 替换 ConversationStore 并显式拆分终态分支"
```

---

### Task 3: App 模块 — 拆分 `PostgresConversationStore` 为三个聚焦组件并迁移调用方与测试

**Files:**
- Create: `backend/app/src/main/java/com/dataagent/app/conversation/WorkflowPauseSupport.java`
- Create: `backend/app/src/main/java/com/dataagent/app/conversation/RunContextFactory.java`
- Delete: `backend/app/src/main/java/com/dataagent/app/RunContextFactory.java`
- Create: `backend/app/src/main/java/com/dataagent/app/conversation/ConversationSessionService.java`
- Create: `backend/app/src/main/java/com/dataagent/app/conversation/ConversationHistoryQueryService.java`
- Create: `backend/app/src/main/java/com/dataagent/app/conversation/PostgresRunExecutionStore.java`
- Delete: `backend/app/src/main/java/com/dataagent/app/PostgresConversationStore.java`
- Modify: `backend/app/src/main/java/com/dataagent/app/api/ChatService.java:1-101`
- Modify: `backend/app/src/main/java/com/dataagent/app/config/ChatConfiguration.java:12,113-119`
- Create: `backend/app/src/test/java/com/dataagent/app/conversation/ConversationPersistenceContractTest.java`
- Delete: `backend/app/src/test/java/com/dataagent/app/PostgresConversationStoreContractTest.java`
- Create: `backend/app/src/test/java/com/dataagent/app/workflow/WorkflowTestRunExecutionStore.java`
- Delete: `backend/app/src/test/java/com/dataagent/app/workflow/WorkflowTestConversationStore.java`
- Modify: `backend/app/src/test/java/com/dataagent/app/workflow/DbtModelingWorkflowTest.java`
- Modify: `backend/app/src/test/java/com/dataagent/app/workflow/ExplorationWorkflowsTest.java`
- Modify: `backend/app/src/test/java/com/dataagent/app/persistence/PersistenceNamingIntegrationTest.java`

**Interfaces:**
- Consumes: `RunMessageCursor`, `ChatSessionEntity.toSummary()` from Task 1; `RunExecutionStore` from Task 2.
- Produces:
  - `com.dataagent.app.conversation.WorkflowPauseSupport`（包级 `final` 辅助类）：
    - `static boolean matchesWaitingWorkflow(String workflowInstanceId, WorkflowSnapshot waiting)` -> `waiting != null && workflowInstanceId != null && workflowInstanceId.equals(waiting.instanceId()) && waiting.pendingQuestion() != null`
    - `static AgentLoopState closeExpiredWorkflowPause(AgentLoopState state)` -> 深拷贝 `state`、定位挂起的 `pausedToolCall`、移除后续工具调用、追加 `"工作流暂停点已失效，无法恢复"` 回执，同时执行 `closed.setPendingToolBatch(null)` 与 `closed.setActiveWorkflow(null)`
  - `com.dataagent.app.conversation.RunContextFactory`（从 `com.dataagent.app` 迁入，保持包级可见与原有绑定逻辑不变）
  - `com.dataagent.app.conversation.ConversationSessionService`（`public` `@Service`）：
    - `@Transactional public AcceptedRun acceptChatTurn(AccountIdentity identity, ChatRequest request)`（内部依次调用 `lockAccountAndEnsureIdleSession`、`restoreCheckpointAndLinkWaitingWorkflow`、`validateQuestionReply`、`runContextFactory.create` + `createRunAndClaimWaitingWorkflow`、`recordAcceptedTurnHistory`，返回 `new AcceptedRun(runContext, state)`）
    - `public List<ConversationSummary> listRecentConversations(AccountIdentity identity)`
    - `public void renameConversation(AccountIdentity identity, String sessionId, String title)`
    - `@Transactional public void deleteIdleConversation(AccountIdentity identity, String sessionId)`
    - `@Transactional public void interruptLeftoverRunsOnStartup()`
  - `com.dataagent.app.conversation.ConversationHistoryQueryService`（`public` `@Service`）：
    - `@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ) public Optional<ConversationHistoryView> findConversationHistoryView(AccountIdentity identity, String sessionId)`
    - `static ConversationHistoryView buildHistoryView(ChatSessionEntity session, List<ConversationRun> runs, AgentLoopState latestCheckpoint, String linkedWorkflowId, WorkflowSnapshot waitingWorkflow, OdsBinding odsBinding)`（仅当 `latestCheckpoint != null && linkedWorkflowId != null && WorkflowPauseSupport.matchesWaitingWorkflow(linkedWorkflowId, waitingWorkflow)` 时执行 `latestCheckpoint.setActiveWorkflow(waitingWorkflow)`；通过 `latestCheckpoint == null ? null : latestCheckpoint.pendingQuestion()` 获取 `pendingQuestion`；当 `pendingQuestion == null` 时 `pendingToolCallId` 与 `pendingToolOriginRunId` 均置为 `null`，否则通过 `pendingBatch.pausedToolCall(latestCheckpoint.lastAssistant()).id()` 与 `pendingBatch.origin().runId()` 提取）
  - `com.dataagent.app.conversation.PostgresRunExecutionStore`（`public` `@Service`，实现 `RunExecutionStore`）：
    - 实现 `RunExecutionStore` 全部 9 个 `@Transactional` 方法；在 `completeWorkflowAndRecordNodeEvent`、`pauseWorkflowAndCompleteRunWithCheckpoint`、`abortRunWithoutCheckpoint` 入口最前端先做状态合法性校验（非法抛 `IllegalArgumentException`），再锁定活跃 Run；`pauseWorkflowAndCompleteRunWithCheckpoint` 必须接收 `WorkflowSnapshot saved = workflowStore.finish(...)`、执行 `checkpoint.setActiveWorkflow(saved)` 并用 `saved.progress(WorkflowNodeStatus.WAITING, null)` 记录节点等待事件后再写入 `checkpoints.put(...)`。
  - `com.dataagent.app.api.ChatService`：
    - 构造注入 `ChatProperties properties`、`ConversationSessionService sessionService`、`ConversationHistoryQueryService historyQueryService`、`ChatRuntime runtime`。
  - `com.dataagent.app.config.ChatConfiguration`：
    - `WorkflowRunner workflowRunner(RunExecutionStore store, List<AbstractWorkflowDefinition> definitions, Optional<ReactAgent> chatAgent)`

- [ ] **Step 1: 编写 `ConversationPersistenceContractTest` 并迁移 `app` 测试文件**

删除 `PostgresConversationStoreContractTest.java`，创建 `backend/app/src/test/java/com/dataagent/app/conversation/ConversationPersistenceContractTest.java`：

```java
package com.dataagent.app.conversation;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AcceptedRun;
import com.dataagent.model.agent.AgentLoopState;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.PendingToolBatch;
import com.dataagent.model.persistence.ConversationHistoryView;
import com.dataagent.model.persistence.ConversationRunStatus;
import com.dataagent.model.persistence.RunMessageCursor;
import com.dataagent.model.tool.ToolBatchOrigin;
import com.dataagent.model.workflow.WorkflowNodeStatus;
import com.dataagent.model.workflow.WorkflowPauseCommit;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.persistence.entity.ChatSessionEntity;
import com.dataagent.persistence.service.WorkflowInstancePersistenceService;
import com.dataagent.runtime.helper.ConversationTranscript;
import com.dataagent.runtime.persistence.RunExecutionStore;
import com.dataagent.runtime.workflow.WorkflowGraph;
import java.lang.reflect.Method;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConversationPersistenceContractTest {

    @Test
    void workflowStoreExposesNonLockingFindWaitingAndRunExecutionStoreHasNoStandalonePauseMethod() throws NoSuchMethodException {
        Method findWaiting = WorkflowInstancePersistenceService.class.getMethod("findWaiting", UUID.class, String.class);
        assertNotNull(findWaiting);
        assertEquals(List.of("RUNNING"), WorkflowInstancePersistenceService.INCOMPLETE_TARGET_STATUSES);
        assertTrue(Arrays.stream(RunExecutionStore.class.getMethods())
                .noneMatch(method -> "pauseWorkflow".equals(method.getName())));
    }

    @Test
    void historyQueryUsesRepeatableReadOnlyTransactionAndAcceptTurnDoesNotTakeEventConsumer() throws NoSuchMethodException {
        Method historyView = ConversationHistoryQueryService.class.getMethod(
                "findConversationHistoryView", AccountIdentity.class, String.class);
        Transactional transactional = historyView.getAnnotation(Transactional.class);
        assertNotNull(transactional);
        assertTrue(transactional.readOnly());
        assertEquals(Isolation.REPEATABLE_READ, transactional.isolation());

        List<Method> acceptMethods = Arrays.stream(ConversationSessionService.class.getMethods())
                .filter(method -> method.getName().equals("acceptChatTurn"))
                .toList();
        assertFalse(acceptMethods.isEmpty());
        for (Method method : acceptMethods) {
            assertEquals(AcceptedRun.class, method.getReturnType());
            assertTrue(Arrays.stream(method.getParameterTypes()).noneMatch(Consumer.class::equals));
        }
    }

    @Test
    void workflowPauseRequiresMatchingInstanceAndOpenQuestion() {
        WorkflowSnapshot initial = WorkflowSnapshot.start("dbt-modeling", 1, "review", Map.of());
        WorkflowSnapshot waiting = initial.withHumanQuestion(new PendingQuestion("review-2", "第二次审阅", List.of()), Map.of());
        WorkflowSnapshot other = WorkflowSnapshot.start("dbt-modeling", 1, "review", Map.of())
                .withHumanQuestion(waiting.pendingQuestion(), Map.of());

        assertTrue(WorkflowPauseSupport.matchesWaitingWorkflow(waiting.instanceId(), waiting));
        assertFalse(WorkflowPauseSupport.matchesWaitingWorkflow(initial.instanceId(), initial));
        assertFalse(WorkflowPauseSupport.matchesWaitingWorkflow(waiting.instanceId(), other));
        assertFalse(WorkflowPauseSupport.matchesWaitingWorkflow(waiting.instanceId(), null));
        assertFalse(WorkflowPauseSupport.matchesWaitingWorkflow(null, waiting));
    }

    @Test
    void closeExpiredWorkflowPauseTruncatesTrailingCallsClearsActiveWorkflowAndPreservesOriginalState() {
        ToolCall preCall = new ToolCall("c-pre", "function", "search", "{}");
        ToolCall wfCall = new ToolCall("c-wf", "function", "startWorkFlow", "{}");
        ToolCall tailCall = new ToolCall("c-tail", "function", "memory_search", "{}");
        ToolResultPart preReceipt = ConversationTranscript.toolResult(preCall, "found");
        AssistantMessage assistant = AssistantMessage.builder().toolCalls(List.of(preCall, wfCall, tailCall)).build();
        AgentLoopState original = new AgentLoopState(List.of(new UserMessage("开始"), assistant));
        original.setPendingToolBatch(PendingToolBatch.awaitingToolResult(
                List.of(preReceipt), new ToolBatchOrigin("r1", 1)));
        original.setActiveWorkflow(WorkflowSnapshot.start("dbt-modeling", 1, "review", Map.of()));

        AgentLoopState closed = WorkflowPauseSupport.closeExpiredWorkflowPause(original);
        assertNotNull(original.getPendingToolBatch());
        assertNotNull(original.getActiveWorkflow());
        assertEquals(3, original.lastAssistant().getToolCalls().size());

        assertNull(closed.getPendingToolBatch());
        assertNull(closed.getActiveWorkflow());
        assertEquals(List.of(preCall, wfCall), ((AssistantMessage) closed.messages().get(1)).getToolCalls());
        ToolResponseMessage response = (ToolResponseMessage) closed.messages().get(2);
        assertEquals(List.of("c-pre", "c-wf"), response.getResults().stream().map(ToolResultPart::id).toList());
        assertEquals("工作流暂停点已失效，无法恢复", response.getResults().get(1).toToolResponse().responseData());
    }

    @Test
    void buildHistoryViewClearsPendingToolMetadataWhenWaitingWorkflowHasExpired() {
        ChatSessionEntity session = new ChatSessionEntity();
        session.setSessionId("s-1");
        session.setTitle("测试会话");
        session.setUpdatedAt(Instant.parse("2026-12-30T12:00:00Z"));

        ToolCall wfCall = new ToolCall("call-wf", "function", "startWorkFlow", "{}");
        AssistantMessage batch = AssistantMessage.builder().toolCalls(List.of(wfCall)).build();
        WorkflowSnapshot waiting = WorkflowSnapshot.start("dbt-modeling", 1, "review", Map.of())
                .withHumanQuestion(new PendingQuestion("q-1", "请审阅", List.of()), Map.of());

        AgentLoopState activeState = new AgentLoopState(List.of(new UserMessage("开始"), batch));
        activeState.setPendingToolBatch(PendingToolBatch.awaitingToolResult(
                List.of(), new ToolBatchOrigin("run-origin", 2)));
        ConversationHistoryView activeView = ConversationHistoryQueryService.buildHistoryView(
                session, List.of(), activeState, waiting.instanceId(), waiting, null);
        assertEquals(waiting.pendingQuestion(), activeView.getPendingQuestion());
        assertEquals("call-wf", activeView.getPendingToolCallId());
        assertEquals("run-origin", activeView.getPendingToolOriginRunId());

        AgentLoopState expiredState = new AgentLoopState(List.of(new UserMessage("开始"), batch));
        expiredState.setPendingToolBatch(PendingToolBatch.awaitingToolResult(
                List.of(), new ToolBatchOrigin("run-origin", 2)));
        ConversationHistoryView expiredView = ConversationHistoryQueryService.buildHistoryView(
                session, List.of(), expiredState, waiting.instanceId(), null, null);
        assertNull(expiredView.getPendingQuestion());
        assertNull(expiredView.getPendingToolCallId());
        assertNull(expiredView.getPendingToolOriginRunId());
    }

    @Test
    void postgresRunExecutionStoreValidatesWorkflowAndTerminalInvariantsBeforeTouchingDatabase() {
        PostgresRunExecutionStore store = new PostgresRunExecutionStore(null, null, null, null, null);
        AccountIdentity identity = new AccountIdentity(UUID.randomUUID());
        RunMessageCursor cursor = new RunMessageCursor(identity, "run-1", 2, 1);
        AgentLoopState state = new AgentLoopState(List.of());
        AssistantMessage answer = new AssistantMessage("回复");
        WorkflowSnapshot running = WorkflowSnapshot.start("dbt-modeling", 1, "draft", Map.of());
        WorkflowSnapshot waiting = running.withHumanQuestion(new PendingQuestion("q-1", "确认？", List.of()), Map.of());

        assertThrows(IllegalArgumentException.class, () -> store.pauseWorkflowAndCompleteRunWithCheckpoint(
                cursor, state, answer, null));
        assertThrows(IllegalArgumentException.class, () -> store.pauseWorkflowAndCompleteRunWithCheckpoint(
                cursor, state, answer, new WorkflowPauseCommit(running, running.nextNode("review", Map.of()))));

        assertThrows(IllegalArgumentException.class, () -> store.completeWorkflowAndRecordNodeEvent(
                identity, "run-1", running, running.nextNode("review", Map.of()),
                running.progress(WorkflowNodeStatus.COMPLETED, null)));
        assertThrows(IllegalArgumentException.class, () -> store.completeWorkflowAndRecordNodeEvent(
                identity, "run-1", running, waiting.nextNode(WorkflowGraph.END, Map.of()).withHumanQuestion(waiting.pendingQuestion(), Map.of()),
                running.progress(WorkflowNodeStatus.COMPLETED, null)));

        assertThrows(IllegalArgumentException.class, () -> store.abortRunWithoutCheckpoint(
                cursor, ConversationRunStatus.RUNNING, "invalid", null));
        assertThrows(IllegalArgumentException.class, () -> store.abortRunWithoutCheckpoint(
                cursor, ConversationRunStatus.COMPLETED, "invalid", null));
    }
}
```

同时：
- 删除 `WorkflowTestConversationStore.java`，创建 `WorkflowTestRunExecutionStore.java` 实现 `RunExecutionStore`（保留最新主干的 `restoreChat()`、`claimWaitingChat()`、`ConversationTranscript.copyState(checkpoint)` 以及暂停时 `checkpoint.setActiveWorkflow(workflow)`），同步更新 `DbtModelingWorkflowTest.java` 与 `ExplorationWorkflowsTest.java`；
- 更新 `PersistenceNamingIntegrationTest.java` 中全部 `PostgresConversationStore` / `ConversationStore` 引用：
  - `begin(...)` 改为 `bean(ConversationSessionService.class).acceptChatTurn(...)`；
  - `getConversationHistoryView(...)` 改为 `bean(ConversationHistoryQueryService.class).findConversationHistoryView(...)`；
  - `interruptActive()` 改为 `bean(ConversationSessionService.class).interruptLeftoverRunsOnStartup()`；
  - 运行期写入调用切到 `bean(PostgresRunExecutionStore.class)`（或 `RunExecutionStore`）的新方法签名（其中无暂停时调 `completeRunWithCheckpoint`，带 `pauseCommit != null` 时调 `pauseWorkflowAndCompleteRunWithCheckpoint`，异常终态调 `abortRunWithoutCheckpoint`，均传入 `new RunMessageCursor(identity, runId, messageSequence, modelIteration)`）；
  - `renamedServicesWireWithoutDuplicateBeans` 断言 `assertEquals(1, context.getBeansOfType(RunExecutionStore.class).size())`；
  - `memoryRuntime(...)` 参数改为 `RunExecutionStore store`，手动构造 `new ChatService(...)` 的两处改为 `new ChatService(bean(ChatProperties.class), bean(ConversationSessionService.class), bean(ConversationHistoryQueryService.class), runtime)`。

- [ ] **Step 2: 运行 `app` 模块测试确认编译失败**

Run: `./mvnw -pl backend/app -am test -Dtest=ConversationPersistenceContractTest`
Expected: FAIL（`com.dataagent.app.conversation` 下的新组件尚未创建）。

- [ ] **Step 3: 实现 `com.dataagent.app.conversation` 各组件，更新 `ChatService` / `ChatConfiguration` 并删除 `PostgresConversationStore`**

按 **Interfaces** 与设计文档第 5.4 节：
1. 将 `RunContextFactory` 迁入 `com.dataagent.app.conversation` 并删除旧文件；
2. 创建 `WorkflowPauseSupport.java`、`ConversationSessionService.java`、`ConversationHistoryQueryService.java`、`PostgresRunExecutionStore.java`；
3. 更新 `ChatService.java` 与 `ChatConfiguration.java`；
4. 删除 `backend/app/src/main/java/com/dataagent/app/PostgresConversationStore.java`。

- [ ] **Step 4: 运行全量后端编译与单元测试，并确认代码中无残留旧类名或 `var` / 内部类违规**

Run: `./mvnw test`
Expected: BUILD SUCCESS，所有模块单元测试与测试代码编译（含 `PersistenceNamingIntegrationTest` 编译）全部通过。

Run: `rg "PostgresConversationStore|ConversationStore" backend/`
Expected: 无任何匹配输出（退出码 1）。

- [ ] **Step 5: 提交 Task 3**

```bash
git add backend/app
git commit -m "refactor(app): 拆分 PostgresConversationStore 为会话管理、只读历史查询与运行期持久化服务"
```
