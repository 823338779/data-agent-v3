# 快照链表化、纯净工具批次与工作流启动确认 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 将主 Agent 与活动工作流重构为单向快照链表（`AgentLoopState.activeWorkflow -> WorkflowSnapshot -> PausedAgentNode.agentState`），剥离 `PendingToolBatch` 中的工作流字段与快照中的 ReAct 轮次计数，并将 `startWorkFlow` 改造为需用户确认后才真正启动工作流的中断型工具。

**Architecture:** `AgentLoopState` 通过 `activeWorkflow` 持有活动 `WorkflowSnapshot`（数据库由 `chat_checkpoint.workflow_instance_id` 外键指向 `workflow_instance.instance_id`），`PendingToolBatch` 仅记录本层未完成回执的工具批次；`ReactAgent` 每次循环均在内存中从 `0` 计数；`StartWorkflowTool` 返回 `AwaitUserInputResult` 展示目标工作流与 `request`，仅在用户确认时由 `ToolBatchExecutor` 交接 `WorkflowRunner.start` 挂接链表，取消或自由文本反馈则直接回填回执交回主 Agent。

**Tech Stack:** Java 21, Spring Boot 4.2, Spring AI 2.1, MyBatis-Plus, Flyway, PostgreSQL, Fastjson2, Jackson 3 (`tools.jackson`), React 19, TypeScript 7, Vitest.

**Spec:** [docs/superpowers/specs/2026-12-30-snapshot-linked-list-design.md](file:///home/antigravity/823338779/data-agent-v3/docs/superpowers/specs/2026-12-30-snapshot-linked-list-design.md)

## Global Constraints

- 禁止防御性编程，直白清楚表达业务目的和逻辑。
- 禁止使用 `var` 声明 Java 变量。
- 禁止内部类（Builder 除外），所有生产代码与测试代码类型必须定义为独立文件中的顶层类型。
- 除数据库 Entity（保留在 `com.dataagent.persistence.entity`）外，纯数据无业务逻辑类型统一归属 `model` 模块 `com.dataagent.model.<使用域>`。
- `ChatCheckpointEntity` 的 `pendingToolBatchJson`（`pending_tool_batch`）与 `workflowInstanceId`（`workflow_instance_id`）均须声明 `@TableField(..., updateStrategy = FieldStrategy.ALWAYS)`。
- 无需兼容存量快照数据：`V39__checkpoint_workflow_link.sql` 直接清空 `chat_checkpoint` 并将未终结（`RUNNING`/`WAITING`）的 `workflow_instance` 收口为 `INTERRUPTED`。
- 不得在用户未确认前提前插入 `workflow_instance` 记录或推送 `WORKFLOW_NODE` 事件；不得在任何快照中持久化 ReAct 循环轮次计数。

## Review Focus

1. **同批次 `[前置工具, startWorkFlow, 尾部工具]` 中用户点击取消或输入自由文本修改意见**：前置工具回执保留且不重跑，`startWorkFlow` 收到 `"用户未允许进入工作流，用户回复：<原文>"` 回执，尾部工具写入跳过回执（`TOOL_SKIPPED = "true"`），全程不创建 `workflow_instance`，主 Agent 当轮继续生成回复。（由 Task 4 测试覆盖）
2. **确认回复带首尾空白 vs 附带额外自由文本条件（`" 确认启动工作流 "` vs `"确认启动工作流，但改成近7天"`）**：首尾空白的纯确认动作正常启动工作流；附带额外文本的回复视为修改意见而不误触发原参数工作流。（由 Task 2 与 Task 4 测试覆盖）
3. **跨轮确认后工作流内部再次暂停时的公开回复前缀**：主 Agent 在 Run 1 发出 `"我来帮你探查"` + `startWorkFlow` 确认卡片后，Run 2 用户确认并暂停在工作流内部节点提问时，Run 2 的公开回复只展示当前节点问题，不重复拼接 Run 1 助手正文。（由 Task 4 测试覆盖）
4. **会话曾暂停在工作流（`workflow_instance_id` 非空），下一轮工作流完成或失效收口后原位 `updateById` 更新 `chat_checkpoint`**：`pending_tool_batch` 与 `workflow_instance_id` 两列必须同时清空为 `NULL`；若工作流已 `COMPLETED`/`INTERRUPTED` 而主总结失败，下次 `begin` 必须闭合失效断点并拒绝过期 `questionReply`。（由 Task 3 与 Task 5 测试覆盖）
5. **`startWorkFlow` 挂起等待用户确认期间（尚无任何 `WORKFLOW_NODE` 事件）的前端按钮与回传协议**：界面展示主按钮 `确认启动工作流` 与次按钮 `取消启动`，点击任一按钮均携带 `{ toolCallId }` 发送对应动作文案。（由 Task 6 测试覆盖）

---

## File Structure

- **Model 模块 (`backend/model`)**
  - Delete: `backend/model/src/main/java/com/dataagent/model/chat/PendingBatchMode.java`
  - Modify: `backend/model/src/main/java/com/dataagent/model/chat/PendingToolBatch.java` — 纯化为 `(ToolBatchOrigin origin, List<ToolResultPart> completedReceipts, PendingQuestion pendingQuestion)`
  - Modify: `backend/model/src/main/java/com/dataagent/model/chat/PendingQuestion.java` — 移除未使用且硬编码 `"ask_user"` 的 `verifyAgainst`
  - Modify: `backend/model/src/main/java/com/dataagent/model/agent/AgentLoopState.java` — 新增 `WorkflowSnapshot activeWorkflow` 链表指针，移除 `loopIteration` 与 `bindWorkflowInstanceId`，`pendingQuestion()` 沿链表穿透
  - Modify: `backend/model/src/main/java/com/dataagent/model/agent/AcceptedRun.java` — 收敛为 `(RunContext context, AgentLoopState restoredChatState)`
  - Modify: `backend/model/src/main/java/com/dataagent/model/agent/ChatTurnResult.java` — 收敛为 `(WorkflowPauseCommit pauseCommit)`
  - Test: `backend/model/src/test/java/com/dataagent/model/chat/PendingToolBatchTest.java`, `backend/model/src/test/java/com/dataagent/model/workflow/WorkflowSnapshotTest.java`
- **Tool 模块 (`backend/tool`)**
  - Modify: `backend/tool/src/main/java/com/dataagent/tool/workflow/StartWorkflowTool.java` — 改为返回 `AwaitUserInputResult`，生成展示目标 `workflow` 与 `request` 的确认 `PendingQuestion`，提供 `isConfirmed` 与 `resolveConfirmed`
  - Test: `backend/tool/src/test/java/com/dataagent/tool/ToolSchemaContractTest.java`
- **Persistence 模块 (`backend/persistence`)**
  - Create: `backend/persistence/src/main/resources/db/migration/V39__checkpoint_workflow_link.sql` — 清空旧快照、收口未终结工作流、重命名 `pending_tool_batch`、移除 `business_data`、新增 `workflow_instance_id` 外键列
  - Modify: `backend/persistence/src/main/java/com/dataagent/persistence/entity/ChatCheckpointEntity.java` — 映射 `pending_tool_batch` 与 `workflow_instance_id`（均 `FieldStrategy.ALWAYS`）
  - Modify: `backend/persistence/src/main/java/com/dataagent/persistence/service/CheckpointJsonCodec.java` — 移除 `"mode"` 与 `"fromWorkflowInstanceId"` 编解码
  - Modify: `backend/persistence/src/main/java/com/dataagent/persistence/service/ChatCheckpointPersistenceService.java` — 读写 `workflowInstanceId`
  - Modify: `backend/persistence/src/main/java/com/dataagent/persistence/service/WorkflowInstancePersistenceService.java` — `activeReact` 移除 `"iterations"`，`finish` 返回递增版本后的 `WorkflowSnapshot`
  - Test: `backend/persistence/src/test/java/com/dataagent/persistence/service/PendingToolBatchCodecTest.java`, `backend/persistence/src/test/java/com/dataagent/persistence/service/ChatCheckpointPersistenceContractTest.java`
- **Runtime 模块 (`backend/runtime`)**
  - Modify: `backend/runtime/src/main/java/com/dataagent/runtime/helper/ConversationTranscript.java` — 删除 `copyChatState`，`copyState` 递归深拷贝 `activeWorkflow` 链表
  - Modify: `backend/runtime/src/main/java/com/dataagent/runtime/toolexecutor/ToolBatchExecutor.java` — 统一中断挂起入口，`resumePausedBatch` 区分 `startWorkFlow` 确认交接 vs 取消/自由文本回退 vs `ask_user` 续答
  - Modify: `backend/runtime/src/main/java/com/dataagent/runtime/agent/ReactAgent.java` — `reactLoop` 局部变量从 `0` 计数，`run` 支持确认 `startWorkFlow` 直接返回 `handoff`
  - Modify: `backend/runtime/src/main/java/com/dataagent/runtime/workflow/WorkflowRunner.java` — `start`、`resume`、`drive` 全程同步维护 `chatState.activeWorkflow`
  - Modify: `backend/runtime/src/main/java/com/dataagent/runtime/agent/ChatRuntime.java` — 基于 `chatState.inWorkflow()` 直线调度，仅在同 Run 发起批次时拼接原助手正文前缀
  - Test: `backend/runtime/src/test/java/com/dataagent/runtime/helper/ConversationTranscriptStateTest.java`, `backend/runtime/src/test/java/com/dataagent/runtime/agent/AgentExtensionsTest.java`, `backend/runtime/src/test/java/com/dataagent/runtime/workflow/WorkflowNodeContextTest.java`, `backend/runtime/src/test/java/com/dataagent/runtime/agent/RecordingConversationStore.java`, `backend/runtime/src/test/java/com/dataagent/runtime/agent/ChatRuntimeTest.java`
- **App 模块 (`backend/app`)**
  - Modify: `backend/app/src/main/java/com/dataagent/app/PostgresConversationStore.java` — 按 `checkpoint.getWorkflowInstanceId()` 装载并挂接 `activeWorkflow`，统一通过 `state.pendingQuestion()` 校验问题，失效收口同步清空链表指针
  - Modify: `backend/app/src/main/java/com/dataagent/app/config/ChatConfiguration.java` — 主提示词说明 `startWorkFlow` 会先请求用户确认
  - Test: `backend/app/src/test/java/com/dataagent/app/PostgresConversationStoreContractTest.java`, `backend/app/src/test/java/com/dataagent/app/workflow/WorkflowTestConversationStore.java`, `backend/app/src/test/java/com/dataagent/app/workflow/ExplorationWorkflowsTest.java`, `backend/app/src/test/java/com/dataagent/app/workflow/DbtModelingWorkflowTest.java`, `backend/app/src/test/java/com/dataagent/app/persistence/PersistenceNamingIntegrationTest.java`
- **Frontend (`frontend`)**
  - Modify: `frontend/src/types.ts` — 新增 `'startWorkflow'` 问题类型与 `'confirmWorkflow' | 'cancelWorkflow'` 动作枚举
  - Modify: `frontend/src/App.tsx` — 新增 `确认启动工作流`（主按钮）与 `取消启动`（次按钮）文案及 `startWorkFlow` 待确认状态文案
  - Test: `frontend/src/App.memory.test.tsx`

---

### Task 1: Model 层快照链表与纯净 `PendingToolBatch`

**Files:**
- Delete: `backend/model/src/main/java/com/dataagent/model/chat/PendingBatchMode.java`
- Modify: `backend/model/src/main/java/com/dataagent/model/chat/PendingToolBatch.java`
- Modify: `backend/model/src/main/java/com/dataagent/model/chat/PendingQuestion.java`
- Modify: `backend/model/src/main/java/com/dataagent/model/agent/AgentLoopState.java`
- Modify: `backend/model/src/main/java/com/dataagent/model/agent/AcceptedRun.java`
- Modify: `backend/model/src/main/java/com/dataagent/model/agent/ChatTurnResult.java`
- Test: `backend/model/src/test/java/com/dataagent/model/chat/PendingToolBatchTest.java`
- Test: `backend/model/src/test/java/com/dataagent/model/workflow/WorkflowSnapshotTest.java`

**Interfaces:**
- Consumes: `ToolBatchOrigin`, `PendingQuestion`, `WorkflowSnapshot`, `WorkflowPauseCommit`, `RunContext`
- Produces:
  - `PendingToolBatch(ToolBatchOrigin origin, List<ToolResultPart> completedReceipts, PendingQuestion pendingQuestion)`
  - `PendingToolBatch.awaitingUserAnswer(PendingQuestion pendingQuestion, List<ToolResultPart> completedReceipts, ToolBatchOrigin origin)`
  - `PendingToolBatch.awaitingToolResult(List<ToolResultPart> completedReceipts, ToolBatchOrigin origin)`
  - `PendingToolBatch#pausedToolCall(AssistantMessage batch)`
  - `AgentLoopState#getActiveWorkflow()`, `AgentLoopState#setActiveWorkflow(WorkflowSnapshot)`, `AgentLoopState#inWorkflow()`, `AgentLoopState#activeWorkflowInstanceId()`, `AgentLoopState#pendingQuestion()`（移除 `loopIteration` 与 `bindWorkflowInstanceId`）
  - `AcceptedRun(RunContext context, AgentLoopState restoredChatState)`
  - `ChatTurnResult(WorkflowPauseCommit pauseCommit)`, `ChatTurnResult.completed()`, `ChatTurnResult.awaitingWorkflow(WorkflowPauseCommit)`

- [ ] **Step 1: 更新 `PendingToolBatchTest` 与 `WorkflowSnapshotTest` 为快照链表及无 `PendingBatchMode` 契约**

在 `PendingToolBatchTest.java` 中断言：
- `Class.forName("com.dataagent.model.chat.PendingBatchMode")` 抛出 `ClassNotFoundException`；
- `PendingToolBatch.awaitingUserAnswer(question, List.of(), new ToolBatchOrigin("run-1", 2))` 同时支持匹配 `"ask_user"` 和 `"startWorkFlow"` 调用（只要 `question.toolCallId().equals(paused.id())`）；
- `PendingToolBatch.awaitingToolResult(List.of(), new ToolBatchOrigin("run-1", 2))` 的 `pendingQuestion()` 为 `null`，可匹配 `"startWorkFlow"` 调用，但遇到 `"ask_user"` 调用时抛出 `IllegalStateException`；
- 前缀不匹配或无剩余调用时 `pausedToolCall` 抛出 `IllegalStateException`。

在 `WorkflowSnapshotTest.java` 中断言：
- `AcceptedRun.class.getRecordComponents()` 字段名为 `List.of("context", "restoredChatState")`；
- `ChatTurnResult.class.getRecordComponents()` 字段名为 `List.of("pauseCommit")`；
- `Arrays.stream(AgentLoopState.class.getDeclaredFields()).noneMatch(f -> "loopIteration".equals(f.getName()))`；
- `AgentLoopState` 链表穿透：当 `state.setPendingToolBatch(PendingToolBatch.awaitingToolResult(...))` 且 `state.setActiveWorkflow(workflowWithPausedSubAgentQuestion)` 时，`state.inWorkflow()` 为 `true`，`state.activeWorkflowInstanceId()` 等于 `workflow.instanceId()`，`state.pendingQuestion()` 直接返回子节点 `agentQuestion`；`state.setActiveWorkflow(null)` 后 `state.inWorkflow()` 为 `false` 且 `state.pendingQuestion()` 为 `null`。

- [ ] **Step 2: 运行 `model` 模块测试验证失败**

Run: `mvn test -f backend/pom.xml -pl model`
Expected: FAIL（编译失败：`PendingToolBatch.awaitingToolResult`、`AgentLoopState.setActiveWorkflow` 未定义，`AcceptedRun` 构造参数不匹配）

- [ ] **Step 3: 实现 `model` 层类型精简与链表指针**

1. 删除 `PendingBatchMode.java`；删除 `PendingQuestion.java` 中未使用的 `verifyAgainst(AssistantMessage)` 方法。
2. 修改 `PendingToolBatch.java` 为 `public record PendingToolBatch(ToolBatchOrigin origin, List<ToolResultPart> completedReceipts, PendingQuestion pendingQuestion)`，紧凑构造器校验 `Objects.requireNonNull(origin, "工具批次来源不能为空")` 并复制 `completedReceipts`；保留静态工厂 `awaitingUserAnswer`（校验 `pendingQuestion != null`）与 `awaitingToolResult`（`pendingQuestion` 传 `null`）；`pausedToolCall(AssistantMessage batch)` 在 `pendingQuestion != null` 时校验 `pendingQuestion.toolCallId().equals(paused.id())`，在 `pendingQuestion == null` 时校验 `!"ask_user".equals(paused.name())`。
3. 修改 `AgentLoopState.java`：移除 `loopIteration` 与 `bindWorkflowInstanceId`；新增 `@Getter @Setter private WorkflowSnapshot activeWorkflow;`；`inWorkflow()` 返回 `activeWorkflow != null`；`activeWorkflowInstanceId()` 返回 `activeWorkflow == null ? null : activeWorkflow.instanceId()`；`pendingQuestion()` 返回 `activeWorkflow != null ? activeWorkflow.pendingQuestion() : (pendingToolBatch == null ? null : pendingToolBatch.pendingQuestion())`。
4. 修改 `AcceptedRun.java` 为 `public record AcceptedRun(RunContext context, AgentLoopState restoredChatState) {}`。
5. 修改 `ChatTurnResult.java` 为 `public record ChatTurnResult(WorkflowPauseCommit pauseCommit)`，仅保留 `completed()`（返回 `new ChatTurnResult(null)`）与 `awaitingWorkflow(WorkflowPauseCommit pauseCommit)`（校验 `Objects.requireNonNull(pauseCommit)`）。

- [ ] **Step 4: 运行 `model` 模块测试确认通过**

Run: `mvn test -f backend/pom.xml -pl model`
Expected: PASS

- [ ] **Step 5: 提交 Task 1**

```bash
git add backend/model
git commit -m "refactor(model): 建立 AgentLoopState 工作流快照链表并剥离 PendingToolBatch 工作流耦合"
```

---

### Task 2: `StartWorkflowTool` 启动前中断确认改造

**Files:**
- Modify: `backend/tool/src/main/java/com/dataagent/tool/workflow/StartWorkflowTool.java`
- Test: `backend/tool/src/test/java/com/dataagent/tool/ToolSchemaContractTest.java`

**Interfaces:**
- Consumes: `AwaitUserInputResult`, `PendingQuestion`, `StartWorkflowArguments`, `StartWorkflowResult`
- Produces:
  - `StartWorkflowTool extends AbstractTool<StartWorkflowArguments, AwaitUserInputResult>`
  - Constants on `StartWorkflowTool`:
    - `public static final String QUESTION_KIND = "startWorkflow";`
    - `public static final String ACTION_CONFIRM = "confirmWorkflow";`
    - `public static final String ACTION_CANCEL = "cancelWorkflow";`
    - `public static final String CONFIRM_REPLY = "确认启动工作流";`
  - `StartWorkflowTool.isConfirmed(String answerText)` -> `boolean`
  - `StartWorkflowTool#resolveConfirmed(String arguments)` -> `StartWorkflowResult`

- [ ] **Step 1: 在 `ToolSchemaContractTest` 编写 `StartWorkflowTool` 中断确认与确认判定单测**

在 `ToolSchemaContractTest.java` 更新 `typedWorkflowRequiresRegistrationAndNonBlankRequest` 并新增断言：
- 调用 `tool.invoke(new ToolCall("wf-call-1", "function", StartWorkflowTool.NAME, "{\"workflow\":\"dbt\",\"request\":\"构建退款汇总表\"}"), new ToolContext(Map.of()))` 返回 `AwaitUserInputResult`；
- 返回的 `PendingQuestion` 满足：`toolCallId()` 为 `"wf-call-1"`，`questionKind()` 为 `"startWorkflow"`，`allowedActions()` 为 `List.of("confirmWorkflow", "cancelWorkflow")`，`answerOptions()` 为空列表，`questionText()` 同时包含 `"dbt"`、`"建模"` 与 `"构建退款汇总表"`；
- `StartWorkflowTool.isConfirmed("确认启动工作流")` 与 `StartWorkflowTool.isConfirmed(" 确认启动工作流 \n")` 为 `true`；
- `StartWorkflowTool.isConfirmed("取消启动")`、`StartWorkflowTool.isConfirmed("确认启动工作流，但改成近7天")`、`StartWorkflowTool.isConfirmed(null)` 均为 `false`；
- `tool.resolveConfirmed("{\"workflow\":\"dbt\",\"request\":\"构建退款汇总表\"}")` 返回 `new StartWorkflowResult("dbt", "构建退款汇总表")`。

- [ ] **Step 2: 运行 `tool` 模块测试验证失败**

Run: `mvn test -f backend/pom.xml -pl model,tool`
Expected: FAIL（`StartWorkflowTool` 仍返回 `StartWorkflowResult`，缺少 `isConfirmed` 与 `resolveConfirmed`）

- [ ] **Step 3: 实现 `StartWorkflowTool` 中断确认与参数复解析**

在 `StartWorkflowTool.java` 中：
1. 将父类泛型改为 `AbstractTool<StartWorkflowArguments, AwaitUserInputResult>`，保存不可变 `Map<String, String> workflowDescriptionsByName`（`Collections.unmodifiableMap(new TreeMap<>(workflowDescriptionsByName))`），工具描述说明调用后将先向用户展示目标工作流与任务要求并等待确认。
2. 定义常量 `QUESTION_KIND = "startWorkflow"`、`ACTION_CONFIRM = "confirmWorkflow"`、`ACTION_CANCEL = "cancelWorkflow"`、`CONFIRM_REPLY = "确认启动工作流"`。
3. 抽取私有校验方法 `StartWorkflowResult validate(StartWorkflowArguments input)`（校验工作流已注册且 `request` 非空白）。
4. `execute(StartWorkflowArguments input, ToolContext context)` 调用 `validate(input)` 后构造 `questionText`：
   ```java
   String description = workflowDescriptionsByName.get(verified.workflowName());
   String questionText = "即将启动工作流 **" + verified.workflowName() + "**（" + description + "），请确认是否允许进入：\n\n"
           + "**任务要求**：\n" + verified.confirmedRequest();
   ```
   返回 `new AwaitUserInputResult(new PendingQuestion(toolCallId(context), questionText, List.of(), QUESTION_KIND, List.of(ACTION_CONFIRM, ACTION_CANCEL)))`。
5. 实现 `public static boolean isConfirmed(String answerText)`（`answerText != null && CONFIRM_REPLY.equals(answerText.strip())`）与 `public StartWorkflowResult resolveConfirmed(String arguments)`（`return validate(parse(arguments));`）。

- [ ] **Step 4: 运行 `tool` 模块测试确认通过**

Run: `mvn test -f backend/pom.xml -pl model,tool`
Expected: PASS

- [ ] **Step 5: 提交 Task 2**

```bash
git add backend/tool
git commit -m "feat(tool): 将 StartWorkflowTool 改为启动前中断确认工具"
```

---

### Task 3: Persistence 层 Flyway `V39` 外键链表指针与快照无轮次编解码

**Files:**
- Create: `backend/persistence/src/main/resources/db/migration/V39__checkpoint_workflow_link.sql`
- Modify: `backend/persistence/src/main/java/com/dataagent/persistence/entity/ChatCheckpointEntity.java`
- Modify: `backend/persistence/src/main/java/com/dataagent/persistence/service/CheckpointJsonCodec.java`
- Modify: `backend/persistence/src/main/java/com/dataagent/persistence/service/ChatCheckpointPersistenceService.java`
- Modify: `backend/persistence/src/main/java/com/dataagent/persistence/service/WorkflowInstancePersistenceService.java`
- Test: `backend/persistence/src/test/java/com/dataagent/persistence/service/ChatCheckpointPersistenceContractTest.java`
- Test: `backend/persistence/src/test/java/com/dataagent/persistence/service/PendingToolBatchCodecTest.java`

**Interfaces:**
- Consumes: Task 1 `PendingToolBatch`, `AgentLoopState`, `WorkflowSnapshot`
- Produces:
  - Flyway `V39__checkpoint_workflow_link.sql`（`chat_checkpoint` 列：`pending_tool_batch`、`workflow_instance_id` FK，无 `business_data`）
  - `ChatCheckpointEntity#getWorkflowInstanceId()`, `ChatCheckpointEntity#setWorkflowInstanceId(String)`
  - `ChatCheckpointPersistenceService#put(UUID userId, String sessionId, String runId, AgentLoopState state)`（自动写入/清空 `workflowInstanceId`）
  - `WorkflowInstancePersistenceService#finish(AccountIdentity identity, String runId, WorkflowSnapshot current, WorkflowSnapshot next)` -> `WorkflowSnapshot`

- [ ] **Step 1: 更新 `ChatCheckpointPersistenceContractTest` 与 `PendingToolBatchCodecTest`**

在 `ChatCheckpointPersistenceContractTest.java` 中断言：
- `pendingToolBatchJson` 的 `@TableField` `value` 为 `"pending_tool_batch"` 且 `updateStrategy` 为 `FieldStrategy.ALWAYS`；
- `workflowInstanceId` 的 `@TableField` `value` 为 `"workflow_instance_id"` 且 `updateStrategy` 为 `FieldStrategy.ALWAYS`；
- `Arrays.stream(ChatCheckpointEntity.class.getDeclaredFields()).noneMatch(f -> "businessDataJson".equals(f.getName()))`；
- `flywayMigrationsHaveUniqueVersionNumbers` 继续通过（包含 `V39`）。

在 `PendingToolBatchCodecTest.java` 中断言：
- `awaitingUserAnswer` 编码键集合为 `Set.of("originRunId", "originAssistantSequence", "completedPrefix", "question")`；
- `awaitingToolResult` 编码键集合为 `Set.of("originRunId", "originAssistantSequence", "completedPrefix")`，解码后 `pendingQuestion()` 为 `null`；
- `WorkflowInstancePersistenceService.encodeSnapshot` 的 `activeReact` 键集合为 `Set.of("agentName", "messages", "pendingBatch")`（不含 `"iterations"`）；
- `ChatCheckpointPersistenceService.put` 在 `state.setActiveWorkflow(snapshot)` 时将 `entity.getWorkflowInstanceId()` 设为 `snapshot.instanceId()`，在随后 `state.setActiveWorkflow(null)` 且 `state.setPendingToolBatch(null)` 再次 `put` 时，更新后的实体 `getWorkflowInstanceId()` 与 `getPendingToolBatchJson()` 均为 `null`。

- [ ] **Step 2: 运行 `persistence` 模块测试验证失败**

Run: `mvn test -f backend/pom.xml -pl model,persistence`
Expected: FAIL（`CheckpointJsonCodec` 仍引用已删除的 `PendingBatchMode`，`ChatCheckpointEntity` 缺少 `workflowInstanceId`）

- [ ] **Step 3: 实现 `V39` 迁移脚本、实体映射与快照编解码精简**

1. 创建 `backend/persistence/src/main/resources/db/migration/V39__checkpoint_workflow_link.sql`（按 Spec 5.4.1 原文：清空 `chat_checkpoint`，将 `RUNNING`/`WAITING` 且未删除的 `workflow_instance` 更新为 `INTERRUPTED` 并 `version = version + 1`，重命名 `pending_question` 为 `pending_tool_batch`，删除 `business_data`，新增 `workflow_instance_id varchar(36)` 及 `(user_id, session_id, workflow_instance_id)` 外键指向 `workflow_instance`）。
2. 修改 `ChatCheckpointEntity.java`：移除 `businessDataJson`；`pendingToolBatchJson` 注解改为 `@TableField(value = "pending_tool_batch", typeHandler = JsonbTypeHandler.class, jdbcType = JdbcType.OTHER, updateStrategy = FieldStrategy.ALWAYS)`；新增 `@TableField(value = "workflow_instance_id", updateStrategy = FieldStrategy.ALWAYS) private String workflowInstanceId;`。
3. 修改 `CheckpointJsonCodec.java`：`encodePendingBatch` 仅输出 `originRunId`、`originAssistantSequence`、`completedPrefix` 及非空时的 `question`；`restorePendingBatch` 按 `stored.getJSONObject("question")` 是否为 `null` 分别调用 `PendingToolBatch.awaitingToolResult(completedReceipts, origin)` 或 `PendingToolBatch.awaitingUserAnswer(decodeQuestion(question), completedReceipts, origin)`。
4. 修改 `ChatCheckpointPersistenceService.java`：`put` 移除 `businessDataJson`，写入 `String workflowInstanceId = state.activeWorkflowInstanceId();` 到 `row.setWorkflowInstanceId(workflowInstanceId)`。
5. 修改 `WorkflowInstancePersistenceService.java`：`encodeSnapshot` 移除 `"iterations"`，`decodeSnapshot` 移除 `state.setLoopIteration(...)`；将 `public void finish(...)` 改为 `public WorkflowSnapshot finish(...)` 并返回 `saveSnapshot(...)` 的结果。

- [ ] **Step 4: 运行 `persistence` 模块测试确认通过**

Run: `mvn test -f backend/pom.xml -pl model,persistence`
Expected: PASS

- [ ] **Step 5: 提交 Task 3**

```bash
git add backend/persistence
git commit -m "feat(persistence): 新增 chat_checkpoint 工作流外键指针并移除快照轮次字段"
```

---

### Task 4: Runtime 层链表推进、内存 0 计数与 `startWorkFlow` 确认/取消分流

**Files:**
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/helper/ConversationTranscript.java`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/toolexecutor/ToolBatchExecutor.java`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/agent/ReactAgent.java`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/workflow/WorkflowRunner.java`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/agent/ChatRuntime.java`
- Test: `backend/runtime/src/test/java/com/dataagent/runtime/helper/ConversationTranscriptStateTest.java`
- Test: `backend/runtime/src/test/java/com/dataagent/runtime/agent/AgentExtensionsTest.java`
- Test: `backend/runtime/src/test/java/com/dataagent/runtime/workflow/WorkflowNodeContextTest.java`
- Test: `backend/runtime/src/test/java/com/dataagent/runtime/agent/RecordingConversationStore.java`
- Test: `backend/runtime/src/test/java/com/dataagent/runtime/agent/ChatRuntimeTest.java`

**Interfaces:**
- Consumes: Task 1 `AgentLoopState`, `PendingToolBatch`, `AcceptedRun`, `ChatTurnResult`; Task 2 `StartWorkflowTool.isConfirmed`, `StartWorkflowTool#resolveConfirmed`
- Produces:
  - `ConversationTranscript.copyState(AgentLoopState)`（递归深拷贝 `activeWorkflow` 链表，无 `copyChatState`）
  - `ToolBatchExecutor#resumePausedBatch(String answerText)` -> `ReactRunResult`
  - `WorkflowRunner#start(RunExecution runExecution, AgentLoopState chatState, StartWorkflowResult start)` -> `WorkflowExecutionResult`
  - `WorkflowRunner#resume(RunExecution runExecution, AgentLoopState chatState, String answerText)` -> `WorkflowExecutionResult`

- [ ] **Step 1: 更新 `runtime` 测试并新增 Review Focus 1–3 用例**

1. `ConversationTranscriptStateTest.java`：移除 `loopIteration` 与 `copyChatState` 断言；新增断言验证当 `source.setActiveWorkflow(snapshotWithVariablesAndPausedSubAgent)` 时，`ConversationTranscript.copyState(source)` 深拷贝后的 `activeWorkflow.variables()` 与子节点 `pausedAgent().agentState().messages()` 修改互不影响。
2. `AgentExtensionsTest.java`：将第 79 行拦截器中的 `state.getLoopIteration() == 1` 改为使用 `AtomicInteger calls = new AtomicInteger();` 判断 `calls.incrementAndGet() == 1`。
3. `WorkflowNodeContextTest.java`：移除 `oldAgent.setLoopIteration(100)`。
4. `RecordingConversationStore.java`：将 `copyChatState` 改为 `copyState`；`finishCompleted` 在 `workflowPause != null` 时执行 `state.setActiveWorkflow(workflow)` 后再 `this.checkpoint = ConversationTranscript.copyState(state)`；提供 `AgentLoopState claimWaitingChat()` 辅助方法（拷贝 `checkpoint`，若 `activeWorkflow != null` 则将其替换为 `workflow.withVersion(workflow.instanceVersion() + 1)` 以模拟 `claim`）。
5. `ChatRuntimeTest.java`：
   - 适配二参 `new AcceptedRun(context, restoredChatState)`；所有主模型发起 `startWorkFlow` 的既有流程改为“首轮挂起产出 `startWorkflow` 确认问题（`store.workflow` 仍为 `null`）-> 次轮传入 `"确认启动工作流"` 真正启动工作流”；
   - 将旧测试 `pausedAtLimitOnlyFinishesReceipts`（原依赖跨轮持久化 `iterations=100`）替换为验证暂停子 Agent 续答恢复时 ReAct 轮次在内存中从 `0` 重新计数（正常推进不触发 `ITERATION_LIMIT`），并保留单次执行超过 100 轮抛 `ITERATION_LIMIT` 的用例；
   - 新增 **Review Focus 1 & 2 测试** `rejectingOrModifyingStartWorkflowSkipsTrailingToolsWithoutCreatingWorkflowInstance`：批次 `[echo("pre"), startWorkFlow, echo("tail")]` 首轮挂起确认；次轮用户输入 `"确认启动工作流，但改成近7天"`（或 `"取消启动"`）后，`store.workflow` 仍为 `null`，`pre` 不重跑，`startWorkFlow` 回执内容为 `"用户未允许进入工作流，用户回复：确认启动工作流，但改成近7天"`，`tail` 被跳过（`TOOL_SKIPPED`），主模型在同一轮收到回执并直接输出调整后的回复；
   - 新增 **Review Focus 3 测试** `resumedWorkflowPauseDoesNotRepeatOriginRunAssistantPreface`：Run 1 主模型输出正文 `"我先为你启动流程。"` 并调用 `startWorkFlow`，Run 1 `store.answer.getText()` 包含该前缀与确认问题；Run 2 用户回复 `"确认启动工作流"`，工作流在内部节点提问 `"请选择口径"` 暂停，断言 Run 2 `store.answer.getText()` 精确等于 `"请选择口径"`（不重复拼接 `"我先为你启动流程。"`）。

- [ ] **Step 2: 运行 `runtime` 模块测试验证失败**

Run: `mvn test -f backend/pom.xml -pl model,tool,runtime`
Expected: FAIL（`ConversationTranscript`、`ToolBatchExecutor`、`ReactAgent`、`WorkflowRunner`、`ChatRuntime` 尚未适配新签名）

- [ ] **Step 3: 实现 `ConversationTranscript`、`ToolBatchExecutor`、`ReactAgent`、`WorkflowRunner` 与 `ChatRuntime`**

1. `ConversationTranscript.java`：删除 `copyChatState`；`copyState` 适配三参 `new PendingToolBatch(pending.origin(), receipts, pending.pendingQuestion())`，并在 `source.getActiveWorkflow() != null` 时调用私有 `copyWorkflow(WorkflowSnapshot)`（深拷贝 `variables`，若 `pausedAgent != null` 则递归 `copyState(paused.agentState())`）。
2. `ToolBatchExecutor.java`：
   - `executeCalls` 删除 `if (result instanceof StartWorkflowResult)` 分支，所有中断型工具（`ask_user`、`startWorkFlow`）统一由 `if (result instanceof AwaitUserInputResult waiting)` 写入 `PendingToolBatch.awaitingUserAnswer(waiting.pendingQuestion(), receipts, origin)` 并返回 `ReactRunResult.finished()`；
   - 将 `resumeChatAnswer(String answerText)` 替换为 `public ReactRunResult resumePausedBatch(String answerText)`：
     - 取 `PendingToolBatch pending = state.getPendingToolBatch();` 与 `ToolCall pausedCall = pending.pausedToolCall(state.lastAssistant());`；
     - 若 `StartWorkflowTool.NAME.equals(pausedCall.name())`：
       - 若 `StartWorkflowTool.isConfirmed(answerText)`：从 `tools.get(StartWorkflowTool.NAME)` 取 `StartWorkflowTool`（若未注册则写入错误回执 `"Error: 工具未提供或无权调用：startWorkFlow"` 走 `finishPausedBatch` 并返回 `ReactRunResult.finished()`），调用 `resolveConfirmed(pausedCall.arguments())` 得到 `StartWorkflowResult handoff`，执行 `state.setPendingToolBatch(PendingToolBatch.awaitingToolResult(pending.completedReceipts(), pending.origin()))`，返回 `ReactRunResult.handoff(handoff)`；
       - 若未确认：构造回执 `ConversationTranscript.toolResult(pausedCall, "用户未允许进入工作流，用户回复：" + answerText)`，调用 `finishPausedBatch(pending, pausedCall, receipt, 0L, true, runExecution.progress().modelCallCount())`，返回 `ReactRunResult.finished()`；
     - 其余（`ask_user`）：保持原逻辑构造 `answerText` 回执调用 `finishPausedBatch` 并返回 `ReactRunResult.finished()`。
3. `ReactAgent.java`：
   - `run` 中当 `state.getPendingToolBatch() != null` 时调用 `ReactRunResult resumed = batches.resumePausedBatch(answerText); if (resumed.isWorkflowHandoff()) return resumed;`；
   - `reactLoop` 中使用局部变量 `int iterations = 0;`，每次循环检查 `if (iterations >= MAX_MODEL_ITERATIONS) throw new ReactIterationLimitException(); iterations++;`。
4. `WorkflowRunner.java`：
   - `start(RunExecution runExecution, AgentLoopState chatState, StartWorkflowResult start)`：创建 `snapshot` 后立即 `chatState.setActiveWorkflow(snapshot)`，落库 `store.startWorkflow(...)`，再调用 `drive(runExecution, chatState, snapshot, null, startedNanos)`；
   - `resume(RunExecution runExecution, AgentLoopState chatState, String answerText)`：取 `WorkflowSnapshot claimed = chatState.getActiveWorkflow();`（为 `null` 抛 `IllegalStateException("当前状态未关联活动工作流")`），调用 `drive(runExecution, chatState, claimed, answerText, System.nanoTime())`；
   - `drive` 内：当 `next.pendingQuestion() != null` 时 `chatState.setActiveWorkflow(next)` 并返回 `paused`；当到达 `WorkflowGraph.END` 完成 `store.completeWorkflow` 后 `chatState.setActiveWorkflow(null)` 并返回 `completed`；当 `store.advanceWorkflow` 返回 `saved` 后 `chatState.setActiveWorkflow(saved)` 并继续循环。
5. `ChatRuntime.java`：
   - `run` 使用二参 `acceptedRun.restoredChatState()`；
   - `executeTurn(RunExecution runExecution, ReactAgent agent, AgentLoopState chatState, String userInput)` 直线化：
     - 若 `chatState.inWorkflow()`：执行 `workflows.resume(runExecution, chatState, userInput)`；
     - 否则：执行 `ReactRunResult outcome = runMainAgent(runExecution, agent, chatState, userInput);`，若 `!outcome.isWorkflowHandoff()` 直接返回 `ChatTurnResult.completed()`，否则记录 `callModelIteration` 并执行 `workflows.start(runExecution, chatState, outcome.workflowHandoff())`；
     - 对工作流执行结果：若 `workflowResult.isPaused()` 返回 `ChatTurnResult.awaitingWorkflow(workflowResult.pauseCommit())`；否则调用 `agent.resumeAfterWorkflow(...)` 后返回 `ChatTurnResult.completed()`。
   - `finishTurn` 从 `PendingQuestion question = chatState.pendingQuestion();` 读取当前待答问题；`visibleReply(RunExecution runExecution, AgentLoopState state, PendingQuestion question)` 仅当 `question != null` 且 `state.getPendingToolBatch() != null && runExecution.runContext().runId().equals(state.getPendingToolBatch().origin().runId())` 时拼接 `reply.getText()` 前缀，跨 Run 恢复产生的新问题直接返回 `new AssistantMessage(question.questionText())`。

- [ ] **Step 4: 运行 `runtime` 模块测试确认通过**

Run: `mvn test -f backend/pom.xml -pl model,tool,runtime`
Expected: PASS

- [ ] **Step 5: 提交 Task 4**

```bash
git add backend/runtime
git commit -m "feat(runtime): 实现快照链表实时推进、内存零基轮次与工作流启动确认分流"
```

---

### Task 5: App 层 `PostgresConversationStore` 链表装载与集成契约更新

**Files:**
- Modify: `backend/app/src/main/java/com/dataagent/app/PostgresConversationStore.java`
- Modify: `backend/app/src/main/java/com/dataagent/app/config/ChatConfiguration.java`
- Test: `backend/app/src/test/java/com/dataagent/app/PostgresConversationStoreContractTest.java`
- Test: `backend/app/src/test/java/com/dataagent/app/workflow/WorkflowTestConversationStore.java`
- Test: `backend/app/src/test/java/com/dataagent/app/workflow/ExplorationWorkflowsTest.java`
- Test: `backend/app/src/test/java/com/dataagent/app/workflow/DbtModelingWorkflowTest.java`
- Test: `backend/app/src/test/java/com/dataagent/app/persistence/PersistenceNamingIntegrationTest.java`

**Interfaces:**
- Consumes: Task 1–4 全部接口（`AgentLoopState#setActiveWorkflow`, `ChatCheckpointEntity#getWorkflowInstanceId`, `WorkflowInstancePersistenceService#finish`, `StartWorkflowTool.CONFIRM_REPLY`）
- Produces:
  - `PostgresConversationStore.matchesWaitingWorkflow(String workflowInstanceId, WorkflowSnapshot waiting)` -> `boolean`
  - `PostgresConversationStore#begin(AccountIdentity, ChatRequest)` -> `AcceptedRun(runContext, state)`（`WAITING` 工作流已认领并挂载至 `state.getActiveWorkflow()`）

- [ ] **Step 1: 更新 `app` 模块测试并覆盖 Review Focus 4 失效收口契约**

1. `PostgresConversationStoreContractTest.java`：更新 `workflowPauseRequiresMatchingInstanceAndAnOpenQuestion` 调用 `PostgresConversationStore.matchesWaitingWorkflow(String workflowInstanceId, WorkflowSnapshot waiting)`。
2. `WorkflowTestConversationStore.java`：同步 `RecordingConversationStore` 的 `copyState`、`finishCompleted`（`workflowPause != null` 时更新 `state.setActiveWorkflow(workflow)`）与 `claimWaitingChat()` 辅助方法。
3. `ExplorationWorkflowsTest.java` 与 `DbtModelingWorkflowTest.java`：适配二参 `AcceptedRun` 以及 `startWorkFlow` 调用后先确认 `"确认启动工作流"` 再进入工作流的两步流转；新增断言确认阶段 `store.checkpoint.inWorkflow()` 为 `false`、`store.workflow` 为 `null`，确认并暂停在工作流节点后 `store.checkpoint.inWorkflow()` 为 `true` 且 `store.checkpoint.getActiveWorkflow()` 非空。
4. `PersistenceNamingIntegrationTest.java`：
   - 更新 `chat_checkpoint` SQL 列断言为 `pending_tool_batch` 与 `workflow_instance_id`（移除 `business_data` 与 `pending_question` 查询）；
   - 更新 `waitForQuestion`、`pausedWorkflowToolResumesAcrossTwoClaimsAndCompletedWorkflowSurvivesMainFailure` 及 `runDbt` 脚本适配二参 `AcceptedRun`（通过 `accepted.restoredChatState().getActiveWorkflow()` 读取认领快照）及 `startWorkFlow` 启动前确认回复；断言工作流暂停落库后 `chat_checkpoint.workflow_instance_id` 等于实例 ID，收敛或失效收口后 `workflow_instance_id` 与 `pending_tool_batch` 清空且 `restored.getActiveWorkflow()` 为 `null`。

- [ ] **Step 2: 运行全量后端测试验证失败**

Run: `mvn test -f backend/pom.xml`
Expected: FAIL（`PostgresConversationStore` 仍引用 `PendingToolBatch.isWorkflowPause()`、三参 `AcceptedRun` 等旧接口）

- [ ] **Step 3: 实现 `PostgresConversationStore` 链表装配与 `ChatConfiguration` 提示词更新**

1. `PostgresConversationStore.java`：
   - `begin`：读取 `Optional<ChatCheckpointEntity> checkpoint = checkpoints.getLatestCompleted(userId, sessionId);`，解码 `AgentLoopState state = checkpoint.map(checkpoints::decode).orElse(null);`，取 `String linkedWorkflowId = checkpoint.map(ChatCheckpointEntity::getWorkflowInstanceId).orElse(null);`。若 `state != null && linkedWorkflowId != null`，调用 `workflowStore.waiting(userId, sessionId).orElse(null)`：匹配 `matchesWaitingWorkflow(linkedWorkflowId, waiting)` 时先 `state.setActiveWorkflow(waiting)`，否则 `state = closeExpiredWorkflowPause(state)`（内部一并执行 `closed.setPendingToolBatch(null); closed.setActiveWorkflow(null);`）。随后直接取 `PendingQuestion pendingQuestion = state == null ? null : state.pendingQuestion();` 校验 `questionReply`。若 `state != null && state.inWorkflow()`，在 `chatRunPersistenceService.create` 之后执行 `WorkflowSnapshot claimed = workflowStore.claim(userId, sessionId, runId, state.getActiveWorkflow()); state.setActiveWorkflow(claimed);` 并写入 `RUNNING` 节点历史。最后返回 `new AcceptedRun(runContext, state)`。
   - `finishCompleted`：当 `workflowPause != null` 时，调用 `WorkflowSnapshot saved = workflowStore.finish(identity, runId, workflowPause.current(), workflowPause.next()); state.setActiveWorkflow(saved);`，再调用 `checkpoints.put(userId, sessionId, runId, state)`。
   - `getConversationHistoryView`：读取 `checkpoint`，解码 `latest`；若 `checkpoint.getWorkflowInstanceId() != null`，通过 `workflowStore.findWaiting(userId, sessionId)` 校验 `matchesWaitingWorkflow` 后挂接 `latest.setActiveWorkflow(waiting)`；直接由 `PendingQuestion pendingQuestion = latest == null ? null : latest.pendingQuestion();`、`PendingToolBatch pendingBatch = latest == null ? null : latest.getPendingToolBatch();`、`pendingBatch.pausedToolCall(latest.lastAssistant()).id()` 与 `pendingBatch.origin().runId()` 构造 `ConversationHistoryView`。
   - 删除 `resolvePendingQuestion`；`matchesWaitingWorkflow(String workflowInstanceId, WorkflowSnapshot waiting)` 比对 `waiting != null && workflowInstanceId.equals(waiting.instanceId()) && waiting.pendingQuestion() != null`。
2. `ChatConfiguration.java`：在 `mainAgent` 的 `systemPrompt` 任务拆解与流程委派段落补充一句 `"调用 startWorkFlow 会先向用户展示目标工作流与任务要求并等待确认，切勿在同一批次中紧跟依赖工作流结果的后续工具调用。"`。

- [ ] **Step 4: 运行全量后端测试确认全部通过**

Run: `mvn test -f backend/pom.xml`
Expected: PASS（`model`、`sandbox`、`tool`、`runtime`、`persistence`、`app` 全部绿灯）

- [ ] **Step 5: 提交 Task 5**

```bash
git add backend/app
git commit -m "feat(app): 按外键指针装配 AgentLoopState 工作流快照链表并对齐契约测试"
```

---

### Task 6: Frontend 工作流启动确认按钮与挂起状态展示

**Files:**
- Modify: `frontend/src/types.ts`
- Modify: `frontend/src/App.tsx`
- Test: `frontend/src/App.memory.test.tsx`

**Interfaces:**
- Consumes: 后端 `PendingQuestion` JSON：`{ toolCallId, question, options: [], kind: "startWorkflow", actions: ["confirmWorkflow", "cancelWorkflow"], allowFreeText: true }`
- Produces:
  - `WorkflowAction` 新增 `'confirmWorkflow' | 'cancelWorkflow'`
  - `PendingQuestion['kind']` 新增 `'startWorkflow'`
  - `actionLabels.confirmWorkflow = '确认启动工作流'`（`variant="primary"`），`actionLabels.cancelWorkflow = '取消启动'`（`variant="secondary"`）

- [ ] **Step 1: 在 `App.memory.test.tsx` 新增 Review Focus 5 工作流启动确认交互单测**

在 `frontend/src/App.memory.test.tsx` 新增用例 `renders startWorkflow confirmation actions and posts toolCallId feedback on confirm`：
- 构造包含 `startWorkFlow` 工具调用（`id: 'wf-call-1'`, `state: 'pending'`）与 `pendingQuestion: { toolCallId: 'wf-call-1', question: '即将启动工作流 dbt-modeling', options: [], kind: 'startWorkflow', actions: ['confirmWorkflow', 'cancelWorkflow'], allowFreeText: true }` 的会话历史；
- 断言界面渲染出按钮 `'确认启动工作流'` 与 `'取消启动'`；
- 点击 `'确认启动工作流'`，断言发往 `/api/chat/stream` 的请求体包含 `message: '确认启动工作流'` 与 `feedback: { toolCallId: 'wf-call-1' }`。

- [ ] **Step 2: 运行前端单测验证失败**

Run: `npm --prefix frontend test -- --run src/App.memory.test.tsx`
Expected: FAIL（`actionLabels` 未定义 `confirmWorkflow` 与 `cancelWorkflow`，按钮文案为空）

- [ ] **Step 3: 实现 `types.ts` 与 `App.tsx` 工作流确认按钮映射**

1. `frontend/src/types.ts`：
   - `PendingQuestion.kind` 更新为 `'review' | 'lookup' | 'startWorkflow' | null`；
   - `WorkflowAction` 更新为 `'commit' | 'keepDraft' | 'revise' | 'changeSpec' | 'lookupCommit' | 'confirmWorkflow' | 'cancelWorkflow'`。
2. `frontend/src/App.tsx`：
   - `actionLabels` 增加 `confirmWorkflow: '确认启动工作流', cancelWorkflow: '取消启动'`；
   - 第 720 行动作按钮样式更新为 `variant={action === 'commit' || action === 'confirmWorkflow' ? 'primary' : 'secondary'}`。

- [ ] **Step 4: 运行全量前端单测与类型构建确认通过**

Run: `npm --prefix frontend test -- --run && npm --prefix frontend run build`
Expected: PASS（Vitest 全量通过，`tsc -b && vite build` 零错误）

- [ ] **Step 5: 提交 Task 6**

```bash
git add frontend
git commit -m "feat(frontend): 支持 startWorkFlow 启动前确认与取消快捷操作按钮"
```
