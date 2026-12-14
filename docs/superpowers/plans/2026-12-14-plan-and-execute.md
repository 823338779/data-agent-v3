# Plan and Execute Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 让主 Agent 自主规划和串行执行 Todo，按需委派子 Agent、启动 Workflow，用户在前端能跟踪进度并在答复后继续原步骤。

**Architecture:** 保留主 ReAct 循环，模型选择下一步，运行时校验清单、调用范围和结束条件。独立委派复用单节点 Workflow 的断点。主检查点负责恢复，`chat_run` 中的公开快照供历史与 SSE 共用。

**Tech Stack:** Java 17、Spring Boot 4.2.0、Spring AI 2.1.0、PostgreSQL、Flyway、MyBatis-Plus、JUnit Jupiter、React 19、TypeScript、Vitest。

**Spec:** [已确认的方案 A](../specs/2026-12-14-plan-and-execute-design.md) · 基准提交 `0bcfd6e9`。执行前同时阅读设计和仓库 [AGENTS.md](../../../AGENTS.md)。

## Global Constraints

- 一个会话最多一份执行中的计划，一次推进一个 Todo。主 Agent 决定步骤顺序，运行时不替它选择下一项。简单问答和只要求方案的请求保持原语义。
- 仅主 Agent 有 `write_todos`、`delegate_agent`。后者仅在 `RUNNING` 时开放。两者不得泄漏给节点。保留 `startWorkFlow` 的拼写、dbt 审阅、原 Git 授权及每次 Agent 访问 100 轮上限。
- `executionPlan` 与节点的 `plan` 分开。只从有效待答断点继续，禁止重放不确定的外部操作。等待时 Run 可为 `COMPLETED`，计划仍为 `WAITING_USER`。
- 新类型使用显式 Java 类型，禁止 `var` 和除目标类静态 Builder 外的内部类型，测试同样遵守。数据类型放 `model`，实体保留在 `persistence.entity`。只处理明确的业务错误。无新框架、计划表或额外调度器。
- 使用当前工程的脚本模型和隔离数据库，不调用真实模型、知识库或 Git 远端。工具与内部图只在任务 12 注册到应用。先发布支持新协议的前端，再启用后端。

## Review Focus

1. 同一 `ask_user` ID 在下一轮被复用时，旧反馈必须失效，即使两次都允许自由文本。见任务 7。
2. 已提交的工具回执遇到 SSE 写失败，不能撤销业务结果或重试。写库失败则不能广播未提交的版本。见任务 4。
3. Workflow 已写入 `WAITING`，主检查点尚未提交就重启，只释放失去主断点的实例，保留可恢复实例。见任务 8。
4. 用户在子流程返工意见中取消后续步骤，再次等待后这项决定仍应到达主 Agent，且不出现在公开快照。见任务 7、12。
5. 跨 Run 续答期间，旧历史或迟到事件不能覆盖较新进度，也不能把另一会话的同名计划合入当前消息。见任务 10、11。

---

## 文件分工与执行约定

本计划交付一条端到端能力。任务 1–3 固定数据和持久化，4–7 完成执行和恢复，8–9 接通串行委派，10–11 接通前端，12 组装应用并验收。下表是各任务文件清单中的路径前缀，均相对仓库根目录。

| 前缀 | 目录 | 职责 |
| --- | --- | --- |
| M | `backend/model/src/main/java/com/dataagent/model` | 计划、工具结果、消息协议与快照 |
| T | `backend/tool/src/main/java/com/dataagent/tool` | 工具定义、入参和委派目标 |
| R | `backend/runtime/src/main/java/com/dataagent/runtime` | 计划规则、ReAct、工具批次、工作流运行 |
| D | `backend/persistence/src/main/java/com/dataagent/persistence` | JSON 编解码、会话与实例读写 |
| A | `backend/app/src/main/java/com/dataagent/app` | 会话事务、API 映射和应用注册 |
| SQL | `backend/persistence/src/main/resources/db/migration` | PostgreSQL 迁移 |
| F | `frontend/src` | SSE、会话合并与展示 |

`RT`、`TT`、`DT`、`AT` 是对应 Java 目录把 `src/main` 换成 `src/test` 后的路径。每个类名均指同名独立文件。测试片段列出测试名和关键断言，按相邻用例准备输入，保留原有测试。以下命令从仓库根目录用 PowerShell 执行。

- 首先运行 `mvn -B -ntp -pl ':app' -am '-Dtest=ChatRuntimeTest,WorkflowNodeContextTest,RunPersistenceTest,RunEventPublisherTest,ChatApiNamingContractTest,ConversationViewMapperTest,PendingToolBatchCodecTest,PostgresConversationStoreContractTest' '-Dsurefire.failIfNoSpecifiedTests=false' test` 和 `npm --prefix frontend test -- --run src/conversation.test.ts src/App.navigation.test.tsx`。基线为后端 45 项、前端 6 项通过。
- 标有 **PG** 的步骤复用 `PersistenceNamingIntegrationTest` 和它的随机隔离 schema。使用专用测试库配置 `NAMING_TEST_JDBC_URL`、`NAMING_TEST_DB_USER`、`NAMING_TEST_DB_PASSWORD`，账号需要能创建、清理测试 schema。先确认三项存在，不打印值。`-Dnaming.db.tests=true` 才会启用集成测试，检查该类实际执行，跳过不算通过。
- 每个任务先确认指定用例因预期缺失而失败，再实现并用同一命令复测。Maven 需看到目标类已执行、失败和错误均为 0 且 `BUILD SUCCESS`，Vitest 需看到所选文件和用例全部通过。
- 每个提交只包含本任务列出的实际改动。将其完整路径组成 PowerShell 数组 `$files`，执行 `git add -- $files`、`git diff --cached --check -- $files`，确认范围后执行该任务的提交命令。

### Task 1: 计划数据与合法状态转换

**Files**

- 新增 `M/plan/PlanStatus.java`、`M/plan/TodoStatus.java`、`M/plan/PlanTodo.java`、`M/plan/ExecutionPlan.java`、`M/plan/WriteTodosArguments.java`、`R/plan/PlanRules.java`
- 测试 `RT/plan/PlanRulesTest.java`

**Interfaces**

- Consumes 设计第 3 节的全量清单和有序状态转换。
- Produces `PlanRules` 的静态方法 `ExecutionPlan update(ExecutionPlan current, WriteTodosArguments change, String runId)`、`ExecutionPlan pause(ExecutionPlan plan, String waitingRunId)`、`ExecutionPlan resume(ExecutionPlan waiting, long latestVersion)`、`ExecutionPlan finish(ExecutionPlan plan)`、`ExecutionPlan stop(ExecutionPlan plan)`。首次 `current` 为空。

- [ ] **1. 写失败测试** 用 t1 进行中、t2 待处理建计划，更新时 t1 完成、t3 插到 t2 前并选中。`replansByStableId` 断言 `assertEquals(List.of("t1","t3","t2"), next.todos().stream().map(PlanTodo::id).toList())`、`assertEquals(2L, next.version())`。`rejectsIllegalEdits` 对空清单、重复 ID、双当前项、删项、串计划、篡改历史、待处理直接完成、跳过无原因逐个断言 `assertThrows(IllegalArgumentException.class, () -> PlanRules.update(first, invalid, "r1"))`。`keepsIdentityAcrossHolds` 断言 `assertEquals(8L, PlanRules.resume(waiting, 7L).version())`。
- [ ] **2. 验证失败** 运行 `mvn -B -ntp -pl ':runtime' -am '-Dtest=PlanRulesTest' '-Dsurefire.failIfNoSpecifiedTests=false' test`，预期缺少计划类型和转换入口。
- [ ] **3. 定义数据** `PlanTodo(String id, String title, TodoStatus status, String note)`、`WriteTodosArguments(String planId, String goal, List<PlanTodo> todos)`、`ExecutionPlan(String planId, String originRunId, long version, String goal, PlanStatus status, String waitingRunId, List<PlanTodo> todos)` 均为 record。清单使用不可变副本。`WriteTodosArguments.planId / goal` 和 `PlanTodo.note` 使用 `@ToolParam(required = false)`，由工具和状态规则按场景判定。Todo 枚举为 `PENDING / IN_PROGRESS / COMPLETED / SKIPPED / BLOCKED`，计划枚举为 `RUNNING / WAITING_USER / FINALIZING / COMPLETED / PARTIAL / BLOCKED / STOPPED`。
- [ ] **4. 实现更新** 首次使用 `"plan-" + runId`、`originRunId=runId`、版本 1。仅允许一个进行中项及任意待处理项。后续只允许更新 RUNNING 计划，由旧 ID 索引校验，保留原目标和已完成、已跳过的整项。新增项只能待处理或被选中。待处理项可改标题、调序、选中或注明原因跳过，不允许静默删除。当前项完成、跳过、阻塞或退回待处理都要说明原因或结果。退回待处理时须选中其他项，标为阻塞时不得同时开始其他项。切换与重排一次提交，失败不修改旧值。
- [ ] **5. 实现收尾** 正常推进恰有一个当前项。无当前项且只剩完成、跳过或当前项转受阻时进入 `FINALIZING`，受阻可保留待处理项。`finish` 仅接受该状态，按受阻、部分、全部完成的优先级结束。`pause` 只保存等待标识，`resume` 清除标识，`stop` 保留步骤。每次递增版本，恢复以最近公开版本为基数。
- [ ] **6. 补终态用例** `finishesWithActualOutcome` 分别断言 `assertEquals(PlanStatus.COMPLETED, PlanRules.finish(done).status())`、`assertEquals(PlanStatus.PARTIAL, PlanRules.finish(skipped).status())`、`assertEquals(PlanStatus.BLOCKED, PlanRules.finish(blocked).status())`、`assertEquals(first.todos(), PlanRules.stop(first).todos())`。
- [ ] **7. 验证通过** 重跑步骤 2。确认新增用例及所选回归用例全部通过。
- [ ] **8. 提交** `git commit -m "feat: 定义计划状态与全量更新规则" -- $files`

### Task 2: 把规划与委派定义为类型化工具

**Files**

- 新增 `M/plan/DelegateAgentArguments.java`、`M/tool/UpdatePlanResult.java`、`T/plan/WriteTodosTool.java`、`T/plan/DelegateAgentTool.java`
- 修改 `M/tool/ToolExecutionResult.java`
- 测试 `TT/plan/PlanToolsTest.java`

**Interfaces**

- Consumes 任务 1 的 `WriteTodosArguments`、既有 `AbstractTool<I,O>.invoke(ToolCall, ToolContext)` 和 `StartWorkflowResult(String workflowName, String confirmedRequest)`。
- Produces `UpdatePlanResult(WriteTodosArguments change) implements ToolExecutionResult`，两个工具提供无参构造和 `getToolDefinition()`，常量 `WriteTodosTool.NAME`、`DelegateAgentTool.NAME / AGENT / WORKFLOW`。

- [ ] **1. 写失败测试** `writeReturnsControlRequest` 对创建和更新分别调用 `invoke`，断言 `assertEquals(input, assertInstanceOf(UpdatePlanResult.class, result).change())`。`onlyDelegatesToRegisteredAnalyst` 断言 `assertEquals(new StartWorkflowResult("agent-knowledge-analyst", "核对口径"), result)`，`assertThrows(IllegalArgumentException.class, () -> tool.execute(new DelegateAgentArguments("developer","编辑"), context))`。`acceptsBothInputShapes` 对 schema 断言 `assertEquals(Set.of("todos"), requiredNames)`，并检查 note 可省略。另测空任务、非法 JSON 和非法枚举。
- [ ] **2. 验证失败** 运行 `mvn -B -ntp -pl ':tool' -am '-Dtest=PlanToolsTest' '-Dsurefire.failIfNoSpecifiedTests=false' test`，预期控制结果未获 sealed 接口许可或找不到工具。
- [ ] **3. 定义规划工具** 将 `UpdatePlanResult` 加入 `permits`。`WriteTodosTool extends AbstractTool<WriteTodosArguments, UpdatePlanResult>`，`NAME="write_todos"`。实现 `protected WriteTodosArguments parse(String input)` 与 `public UpdatePlanResult execute(WriteTodosArguments input, ToolContext context)`。沿用项目工具 schema 和 Jackson 解析，goal 与 planId 恰有一个，调用方不得提交空 ID 或空标题，均需完整 todos，拒绝模型传入的运行时字段。
- [ ] **4. 定义委派工具** 新增 `DelegateAgentArguments(String agent, String task)`。`DelegateAgentTool extends AbstractTool<DelegateAgentArguments, StartWorkflowResult>`，`NAME="delegate_agent"`、`AGENT="knowledge-analyst"`、`WORKFLOW="agent-knowledge-analyst"`。`parse(String input)` 返回该参数类型，`execute(DelegateAgentArguments input, ToolContext context)` 仅映射白名单及非空子任务。工具 schema 的 agent 枚举仅包含 AGENT。两工具暂不加组件扫描注解。
- [ ] **5. 验证通过** 重跑步骤 2。确认新增用例及所选回归用例全部通过。
- [ ] **6. 提交** `git commit -m "feat: 定义计划更新和只读委派工具" -- $files`

### Task 3: 保存可恢复状态并投影历史进度

**Files**

- 新增 `M/plan/PlanFeedback.java`、`R/plan/PlanState.java`、`SQL/V32__chat_run_execution_plan.sql`
- 修改 `D/entity/ChatRunEntity.java`、`D/service/ChatRunPersistenceService.java`、`D/service/ChatCheckpointPersistenceService.java`、`D/service/CheckpointJsonCodec.java`、`M/persistence/ConversationRun.java`、`A/PostgresConversationStore.java`、`A/api/ConversationViewMapper.java`
- 测试 `DT/service/PendingToolBatchCodecTest.java`、`AT/api/ConversationViewMapperTest.java`、`AT/persistence/PersistenceNamingIntegrationTest.java`

**Interfaces**

- Consumes 任务 1 的不可变计划。`AgentState.getBusinessData()`、`ChatRunPersistenceService.forSession(UUID userId, String sessionId)`、`ConversationViewMapper.from(ConversationSnapshot snapshot)`。
- Produces `PlanFeedback(String question, String action, String answer)`。`PlanState` 提供静态 `ExecutionPlan current(AgentState state)`、`void put(AgentState state, ExecutionPlan plan)`、`List<PlanFeedback> feedback(AgentState state)`、`void remember(AgentState state, PlanFeedback item)`、`void clearFeedback(AgentState state)`、`void clear(AgentState state)`。`ChatRunPersistenceService` 提供 `void savePlan(UUID userId, String sessionId, String runId, ExecutionPlan plan)`、`ExecutionPlan latestPlan(UUID userId, String sessionId, String planId)`、`ExecutionPlan readPlan(ChatRunEntity row)`。

- [ ] **1. 写失败测试** **PG**。应用测试 `roundTripsPlanAndFeedback` 断言 `assertEquals(plan, PlanState.current(restored))`、`assertEquals(List.of(item), PlanState.feedback(restored))`、`assertNull(PlanState.current(legacy))`。`showsLatestPlanOnlyAtOrigin` 构造 r1、r2、另一计划以及 `write_todos` 调用，断言 `assertEquals(5, view.at("/messages/0/plan/version").asInt())`、`assertTrue(view.at("/messages/1/plan").isMissingNode())`、`assertFalse(view.toString().contains("write_todos"))`。此处 r1、r2 各只放助手消息，另一计划放在 r3。
- [ ] **2. 验证失败** 运行 `mvn -B -ntp -pl ':app' -am '-Dnaming.db.tests=true' '-Dtest=PendingToolBatchCodecTest,ConversationViewMapperTest,PersistenceNamingIntegrationTest' '-Dsurefire.failIfNoSpecifiedTests=false' test`，预期缺少类型或表字段，历史没有 plan。
- [ ] **3. 区分两种数据** `PlanState` 只操作主状态键 `executionPlan` 和 `executionPlanFeedback`。无计划返回 null，缺反馈返回空列表。追加使用新列表，避免副本共享。`CheckpointJsonCodec` 增加 `static void restorePlanData(AgentState state)`，在主检查点 `decode` 显式将对象和列表转换回 record，不触碰节点的 `plan`。持久化模块的 `decodesTypedPlan` 只调用编解码器，断言 `assertInstanceOf(ExecutionPlan.class, state.getBusinessData().get("executionPlan"))`，跨模块断言放应用集成测试。
- [ ] **4. 存储公开快照** 迁移内容为 `ALTER TABLE chat_run ADD COLUMN execution_plan_json jsonb`。`ChatRunEntity` 使用与 `ChatCheckpointEntity` 相同的 `JsonbTypeHandler`、`autoResultMap`，属性 `String executionPlanJson`。`savePlan` 在已锁定的活跃 Run 内按账号、会话、Run 更新一行。`latestPlan` 限定账号、会话及 JSON 的 planId，取最高 version，包含失败后归还待答的 Run。只编码 `ExecutionPlan`。
- [ ] **5. 映射历史** 给 `ConversationRun` 增加可空 `ExecutionPlan plan`，保留四参构造。`readRuns` 填充该字段。`ConversationViewMapper.from` 先按 planId 对版本取最大值，再按 originRunId 放入原助手消息，跳过 `write_todos` 工具卡片。旧记录不输出 plan。
- [ ] **6. 核对隔离** `storesProgressOnlyForOwner` 断言 `assertEquals(plan, runs.latestPlan(owner, session, plan.planId()))`、`assertNull(runs.latestPlan(other, session, plan.planId()))`。同时断言 `assertFalse(row.getExecutionPlanJson().contains("executionPlanFeedback"))`。
- [ ] **7. 验证通过** 重跑步骤 2。确认新增用例及所选回归用例全部通过。
- [ ] **8. 提交** `git commit -m "feat: 存储计划快照并按创建消息展示历史" -- $files`

### Task 4: 原子写入计划回执并推送进度

**Files**

- 修改 `M/agent/AgentEvent.java`、`M/agent/AgentEventType.java`、`R/agent/RunEventPublisher.java`、`R/agent/RunPersistence.java`、`R/persistence/ConversationStore.java`、`R/toolexecutor/ToolBatchExecutor.java`、`A/PostgresConversationStore.java`
- 测试 `RT/agent/RecordingConversationStore.java`、`RT/agent/RunEventPublisherTest.java`、`RT/agent/PlanRuntimeTest.java`、`AT/api/ChatApiNamingContractTest.java`、`AT/persistence/PersistenceNamingIntegrationTest.java`

**Interfaces**

- Consumes 任务 1–3 的 `PlanRules.update`、`UpdatePlanResult.change()`、`PlanState` 与 `savePlan`。
- Produces `static AgentEvent planUpdated(String sessionId, int iteration, ExecutionPlan plan)`、`RunEventPublisher.planUpdated(int iteration, ExecutionPlan plan): void`。`RunPersistence.appendTool(RunState state, ToolBatchOrigin origin, ToolResultPart receipt, long durationMs, ExecutionPlan progress): void` 增加五参重载。`ConversationStore.appendToolResult(AccountIdentity identity, String runId, int messageSequence, int modelIteration, int assistantMessageSequence, ToolResultPart result, long durationMs, ExecutionPlan progress): void`。

- [ ] **1. 写失败测试** **PG**。在新 `PlanRuntimeTest` 复用同包 `ScriptedChatModel`、`RecordingConversationStore` 和 `ChatRuntimeTest` 的构造方式。使用注册了两种新工具、`AskUserTool`、`echo` 的测试 Agent，用 `ToolInterceptor` 记录 echo 实际执行次数。测试辅助方法 `void run(String runId, AgentState state, String input, QuestionReply reply, WorkflowSnapshot claimed)` 通过 `new RunExecution(identity, "s", runId, Map.of(), events::add, store, state, claimed)` 调用 `ChatRuntime.run`。`rejectsMixedBatchBeforeAnyEffect` 让 `echo` 排在 `write_todos` 前，断言 `assertEquals(0, executions.get())`、`assertEquals(2, errors.size())`。`storesBeforePublishing` 脚本依次提交首次计划、完成项和总结，在进度回调内断言 `assertEquals(store.progress, event.getPlan())`。
- [ ] **2. 验证失败** 运行 `mvn -B -ntp -pl ':app' -am '-Dnaming.db.tests=true' '-Dtest=PlanRuntimeTest,RunEventPublisherTest,RunPersistenceTest,ChatApiNamingContractTest,ChatRuntimeTest,PersistenceNamingIntegrationTest' '-Dsurefire.failIfNoSpecifiedTests=false' test`，预期事件类型不存在，批次会执行前面的工具。
- [ ] **3. 扩展事件** 新增 `PLAN_UPDATED` 和 `@JsonInclude(NON_NULL) ExecutionPlan plan`。保留旧八参构造及旧事件字段集合。`type / sessionId / iteration` 沿用已有字段，`text / tool / status` 为 null。`planUpdated` 复用工具事件的发送失败处理，`write_todos` 不发送通用工具卡片。
- [ ] **4. 绑定提交** 同步修改两个存储实现。普通 `appendTool` 委托新重载并传 null。`PostgresConversationStore.appendToolResult` 在原事务写回执，再保存非空进度。`RecordingConversationStore` 增加 `ExecutionPlan progress`，模拟接收失败时不改变该值。
- [ ] **5. 校验整批** 在 `ToolBatchExecutor.execute(AssistantMessage reply, ToolCallingChatOptions options)` 保留原 ID 和权限校验。任何包含 `write_todos` 的批次必须只有它自己。主计划执行时 `ask_user / delegate_agent / startWorkFlow` 也各自独占批次。混用时不调用任何工具，按原 ID 逐一写错误回执并拼成一个 `ToolResponseMessage`。不改变节点和普通会话批次语义。
- [ ] **6. 应用有效回执** `executeRemaining` 识别 `UpdatePlanResult`，用 `PlanRules.update` 算候选值。只有参数和状态错误转为错误回执。正常回执为 `{"planId":"plan-r1","version":1}` 形式。按原序号和关联信息提交，成功后 `PlanState.put`、`clearFeedback`、推送完整进度。数据库异常交给运行失败路径，不能作为参数错误重试。
- [ ] **7. 覆盖提交边界** `doesNotPublishRolledBackPlan` 用隔离 schema 内临时 CHECK 约束拒绝非空进度，调用后立即清除该约束。断言 `assertEquals(receiptsBefore, receiptsAfterFailure)`、`assertTrue(planEvents.isEmpty())`。`doesNotReplayOnBrokenSink` 让首条进度事件的消费者抛异常，断言 `assertEquals(1L, firstCallReceiptCount)`。`keepsWireContract` 断言 `assertEquals("PLAN_UPDATED", json.get("type").asText())`、`assertTrue(json.get("status").isNull())`。
- [ ] **8. 验证通过** 重跑步骤 2。确认新增用例及所选回归用例全部通过。
- [ ] **9. 提交** `git commit -m "feat: 原子提交计划变更并发送进度快照" -- $files`

### Task 5: 主 Agent 选择 Todo 并拦截提前结束

**Files**

- 新增 `R/plan/PlanPrompt.java`
- 修改 `R/agent/ReactAgent.java`、`R/agent/ModelStreamCaller.java`
- 测试 `RT/agent/PlanRuntimeTest.java`、`RT/agent/ChatRuntimeTest.java`

**Interfaces**

- Consumes 任务 1–4 的状态及控制工具。保留 `ReactAgent.run(RunExecution, AgentState, UserAnswer, WorkflowRunner)` 与 `ToolBatchExecutor.resume` 先恢复再调模型。
- Produces `PlanPrompt` 提供 `static List<Message> messages(AgentState state, String correction)`。`ReactAgent` 内 `private Map<String, AgentTool> turnTools(Map<String, AgentTool> tools, AgentState state)`。`ModelStreamCaller.call(RunExecution runExecution, AgentState state, Map<String,AgentTool> tools, Map<String,Object> attributes, ToolCallingChatOptions options, String correction): ModelCallResult`。

- [ ] **1. 写失败测试** `refusesEarlyTextThenFinishes` 脚本依次建计划、返回“已经完成”、调用 echo、写入完成、输出“最终汇总”。断言 `assertEquals(5, model.requests.size())`、`assertFalse(events.stream().anyMatch(e -> "已经完成".equals(e.getText())))`、`assertEquals("最终汇总", store.answer.getText())`。`changesToolsPerTurn` 分别断言 `assertFalse(initial.contains("delegate_agent"))`、`assertTrue(active.contains("delegate_agent"))`、`assertTrue(finalTools.isEmpty())`。
- [ ] **2. 验证失败** 运行 `mvn -B -ntp -pl ':runtime' -am '-Dtest=PlanRuntimeTest,ChatRuntimeTest,AgentExtensionsTest,WorkflowNodeContextTest' '-Dsurefire.failIfNoSpecifiedTests=false' test`，预期模型在第 2 轮就退出或提前暴露文本。
- [ ] **3. 限制每轮能力** `forNode` 固定移除两个新工具及 `startWorkFlow`。以 `state == runExecution.state().chatState()` 识别主对话，并仅在注册了 `write_todos` 时启用计划提示。在 `react` 每轮按状态筛选最初解析的工具，重建 `model.options`，传同一范围给拦截器及批次校验。未建计划隐藏委派，运行中允许委派，`FINALIZING` 不提供工具。恢复使用原批次许可与当前权限的交集。
- [ ] **4. 注入临时指令** `PlanPrompt.messages` 基于现有消息副本组装，合入系统指令且不持久化。明确复杂请求先建计划，只要方案时不执行，普通请求可直接答。运行中提供完整 ID、目标、清单和当前项，要求主 Agent 看完结果再决定，说明自身推理、工具、委派和业务流程的适用场景。总结列明实际结果、不确定项、跳过和阻塞项。保留既有 Git 与 dbt 规则。明确工具完成与业务成功的区别，保留草稿、拒绝、提交未知都不能当成已提交。
- [ ] **5. 阻止提前输出** `ModelStreamCaller` 在 `RUNNING` 时禁止主模型的 `TEXT_DELTA` 和 `partialText` 写入。`ReactAgent` 在追加助手消息前丢弃此时的无工具答复，给下一轮临时指令列出未结项并照常计数。带工具的答复去掉公开引导文字，保留调用 ID、参数及模型协议要求的非文本信息。无计划和总结恢复流式输出。
- [ ] **6. 覆盖压缩与上限** `survivesSummaryAndLimit` 将可见历史压缩后断言 `assertTrue(promptText.contains("plan-r1"))`，连续提前答复到上限时 `assertEquals(ConversationRunStatus.ITERATION_LIMIT, store.status)`。`keepsNodesIndependent` 断言 `assertTrue(Collections.disjoint(nodeTools, Set.of("write_todos","delegate_agent","startWorkFlow")))`，节点提示词无主清单。
- [ ] **7. 验证通过** 重跑步骤 2。确认新增用例及所选回归用例全部通过。
- [ ] **8. 提交** `git commit -m "feat: 在主 ReAct 循环中约束计划推进和总结" -- $files`

### Task 6: 将待答、成功和异常终态与 Run 一起提交

**Files**

- 修改 `R/agent/RunPersistence.java`、`R/agent/ChatRuntime.java`、`R/persistence/ConversationStore.java`、`A/PostgresConversationStore.java`
- 测试 `RT/agent/RecordingConversationStore.java`、`RT/agent/RunPersistenceTest.java`、`RT/agent/PlanRuntimeTest.java`、`AT/persistence/PersistenceNamingIntegrationTest.java`

**Interfaces**

- Consumes 任务 1 的 `pause / finish / stop`，任务 3–4 的持久化与发布接口。
- Produces `RunPersistence.finishCompleted(RunState state, AssistantMessage visible)` 与 `finishIncomplete(RunState state, ConversationRunStatus status, String note)` 返回已提交的 `ExecutionPlan`，无计划返回 null。`ConversationStore` 的 `void finishCompleted(AccountIdentity, String, int, int, AgentState, AssistantMessage, ExecutionPlan)`、`void finishIncomplete(AccountIdentity, String, ConversationRunStatus, String, int, int, AssistantMessage, ExecutionPlan)` 在原参数末尾加入 `progress`。

- [ ] **1. 写失败测试** **PG**。`waitsWithoutClosingPlan` 在 r1 提问时断言 `assertEquals("r1", store.progress.waitingRunId())`、`assertEquals(PlanStatus.WAITING_USER, PlanState.current(store.checkpoint).status())`、`assertEquals(AgentEventType.COMPLETED, last.getEventType())`、`assertNotNull(last.getPendingQuestion())`。`commitsSummaryOnce` 断言 `assertNull(PlanState.current(store.checkpoint))` 和 `assertEquals(PlanStatus.COMPLETED, store.progress.status())`。
- [ ] **2. 验证失败** 运行 `mvn -B -ntp -pl ':app' -am '-Dnaming.db.tests=true' '-Dtest=PlanRuntimeTest,RunPersistenceTest,ChatRuntimeTest,PersistenceNamingIntegrationTest' '-Dsurefire.failIfNoSpecifiedTests=false' test`，预期待答进度仍是 RUNNING 或终态未移除活动计划。
- [ ] **3. 准备收尾快照** `RunPersistence` 复制主状态后处理计划。有挂起批次就 `pause` 并保留计划，无挂起且总结完成就 `finish` 并在副本上 `PlanState.clear`。失败、已确认取消或达上限只对最后已提交计划 `stop`，不覆盖恢复点。无计划保持原路径。
- [ ] **4. 写入事务** 在两个存储实现同步签名，现有集成测试的无计划直接调用补 null。`PostgresConversationStore` 在 `finishRun` 前保存公开进度，成功路径同事务保存回复和检查点，停止路径复用原 Run 状态、原因和已输出正文。已经完成的业务实例保持原状态。
- [ ] **5. 发布有序事件** `ChatRuntime.run` 只在收尾事务成功后发布非空进度，再发布现有终止事件。最终回执与待答正文遵守原字段契约。连接断开不新增取消语义。
- [ ] **6. 覆盖失败** `stopsWithoutReplacingCheckpoint` 对 `FAILED / CANCELLED / ITERATION_LIMIT` 分别走未完成收尾入口，断言 `assertEquals(PlanStatus.STOPPED, store.progress.status())`、`assertSame(previous, store.checkpoint)`。`keepsCompletedWorkflowOnSummaryFailure` 断言 `assertEquals("COMPLETED", store.workflowStatus)`。
- [ ] **7. 验证通过** 重跑步骤 2。确认新增用例及所选回归用例全部通过。
- [ ] **8. 提交** `git commit -m "feat: 联合提交计划终态和主对话检查点" -- $files`

### Task 7: 跨 Run 领取答复并保留子流程中的需求变更

**Files**

- 修改 `M/chat/QuestionReply.java`、`D/service/CheckpointJsonCodec.java`、`A/PostgresConversationStore.java`、`R/agent/ChatRuntime.java`、`R/agent/RunPersistence.java`、`R/persistence/ConversationStore.java`、`R/plan/PlanPrompt.java`
- 测试 `DT/service/PendingToolBatchCodecTest.java`、`RT/agent/RecordingConversationStore.java`、`RT/agent/PlanRuntimeTest.java`、`AT/api/ChatApiNamingContractTest.java`、`AT/persistence/PersistenceNamingIntegrationTest.java`

**Interfaces**

- Consumes 任务 3 的 `latestPlan / remember / clear`、任务 6 的待答检查点。原有 `PendingQuestion.accepts(QuestionReply, String)` 仍校验问题、选项和动作。
- Produces `QuestionReply(@NotBlank String toolCallId, @JsonProperty("action") String selectedAction, String waitingRunId)`。`RunPersistence.rejectWorkflowResume(RunState state, WorkflowSnapshot workflow, String note): ExecutionPlan`，`ConversationStore.rejectWorkflowResume(AccountIdentity identity, String runId, WorkflowSnapshot current, String note, ExecutionPlan progress): void`。

- [ ] **1. 写失败测试** **PG**。`rejectsStaleRoundWithReusedToolId` 令连续两次 `ask_user` 都使用 ID q，第二次等待后断言 `assertThrows(StaleQuestionReplyException.class, () -> begin(owner, session, new UserMessage("旧答复"), new QuestionReply("q", null, firstRunId)))`。`oneClaimWins` 两个并发答复只允许一个成功，断言 `assertEquals(1, accepted.get())`。`carriesDecisionsAcrossTwoPauses` 用原有公开测试 Workflow 返工后再暂停，断言 `assertEquals("最后不用列验证项", PlanState.feedback(restored).get(0).answer())` 和 `assertFalse(publicJson.contains("最后不用列验证项"))`，publicJson 只取 plan。
- [ ] **2. 验证失败** 运行 `mvn -B -ntp -pl ':app' -am '-Dnaming.db.tests=true' '-Dtest=PlanRuntimeTest,PendingToolBatchCodecTest,ChatApiNamingContractTest,PersistenceNamingIntegrationTest,ChatRuntimeTest' '-Dsurefire.failIfNoSpecifiedTests=false' test`，预期缺少等待轮次或同 ID 的旧答复被误领。
- [ ] **3. 兼容原协议** `QuestionReply` 保留二参构造，默认 waitingRunId 为 null。`encodeReply / decodeReply` 仅在有值时写入新键，兼容原双键反馈。`keepsLegacyAndNewReplies` 断言 `assertEquals(Set.of("toolCallId","action"), legacy.keySet())`、`assertEquals("r1", decoded.waitingRunId())`。保留 `pendingQuestion.toolCallId` 和父工具 `pendingToolCallId`，不修改原模型调用 ID。
- [ ] **4. 受理事务** 在 `PostgresConversationStore.begin` 锁内且创建新 Run 前，仅对有计划的有效待答检查点要求 `feedback.waitingRunId` 与该检查点的 `runId` 相同。过期或缺失走原异常。普通问题的备用收尾副本、失配断点的 `closeClaimedQuestion` 和无断点新提问都清除计划及临时反馈。保留本次有效答复使用的原断点。
- [ ] **5. 恢复进度** 领取成功时按 `latestPlan` 的版本调用 `PlanRules.resume`，将结果放回主状态并写到新 Run。`ChatRuntime.run` 在 `STARTED` 后、恢复批次前发 `PLAN_UPDATED(RUNNING)`。对于带实例的答复，按顺序记入主状态的 `PlanFeedback`。直到父调用结束才通过 `PlanPrompt.messages` 把它们作为用户原话交给主 Agent，下一次成功更新后移除。`clearsOnlyAfterAcceptedUpdate` 对非法、合法更新依次断言 `assertEquals(1, PlanState.feedback(state).size())`、`assertTrue(PlanState.feedback(state).isEmpty())`。主对话直接提问仍走原回执。
- [ ] **6. 归还现场** 尚未推进的已领取实例发生工具范围变化时，用 `workflow.answer().questionReply().waitingRunId()` 恢复原问题关联，在当前版本上 `pause`。与归还实例、标记失败同事务写进度，提交后先发等待快照再报错。保留旧检查点，不带入本次未消费的反馈。
- [ ] **7. 覆盖重试** `restoresWaitAndAdvancesVersion` 模拟 v2 等待、v3 领取、v4 归还、v5 重领，断言 `assertEquals(originalId, returned.waitingRunId())`、`assertEquals(5L, retried.version())`。`failedAnswerDoesNotReactivateOldPlan` 断言 `assertNull(PlanState.current(nextQuestion.state().chatState()))`。
- [ ] **8. 验证通过** 重跑步骤 2。确认新增用例及所选回归用例全部通过。
- [ ] **9. 提交** `git commit -m "feat: 按等待轮次恢复计划并保留用户变更" -- $files`

### Task 8: 允许同一 Run 串行切换实例并清理异常等待

**Files**

- 修改 `D/service/ChatRunPersistenceService.java`、`D/service/WorkflowInstanceStore.java`、`A/PostgresConversationStore.java`
- 测试 `AT/persistence/PersistenceNamingIntegrationTest.java`、`AT/PostgresConversationStoreContractTest.java`

**Interfaces**

- Consumes 现有 `ChatRunPersistenceService.bindWorkflowInstance(UUID userId, String sessionId, String runId, String instanceId): boolean`、`workflow_one_open_per_session`、`PostgresConversationStore.matchesWaitingWorkflow(PendingToolBatch, WorkflowSnapshot)`。
- Produces 保留原绑定签名。新增 `ChatRunPersistenceService.activeWithPlan(): List<ChatRunEntity>`、`WorkflowInstanceStore.waitingWithAbnormalOwner(): List<WorkflowInstanceEntity>` 及 `void interruptWaiting(UUID userId, String instanceId, long version)`，由 `PostgresConversationStore.interruptActive()` 统一调用。

- [ ] **1. 写失败测试** **PG**。`rebindsOnlyAfterCompletion` 让同一 Run 先后完成两张图，断言 `assertEquals(second.instanceId(), runs.getById(runId).getWorkflowInstanceId())`、`assertEquals("COMPLETED", workflows.getById(first.instanceId()).getWorkflowStatus())`。`protectsRunningAndWaitingBindings` 分别断言 `assertFalse(runs.bindWorkflowInstance(userId, session, runId, otherId))`，并覆盖不同账号及会话。
- [ ] **2. 验证失败** 运行 `mvn -B -ntp -pl ':app' -am '-Dnaming.db.tests=true' '-Dtest=PersistenceNamingIntegrationTest,PostgresConversationStoreContractTest' '-Dsurefire.failIfNoSpecifiedTests=false' test`，预期第二个实例绑定失败或异常等待占用会话。
- [ ] **3. 收紧重绑定条件** 保留当前 Run 的账号、会话、RUNNING 与行锁条件。将只允许空值改成“为空，或旧实例与本账号、本会话、本 Run 一致且已 COMPLETED”。使用带条件的原子更新和参数绑定。保留原来的实例表记录、外键、版本校验和单活跃实例索引。
- [ ] **4. 清理重启状态** 在现有启动事务中先对仍运行且有计划的 Run 保存 `PlanRules.stop`，复用原中断逻辑标记运行中实例和 Run。扫描归属异常终止 Run 的 WAITING 实例，对照该用户会话最新成功主检查点与待答问题。只对无有效匹配的记录按实例 ID、版本、WAITING 条件改为 INTERRUPTED 并递增版本。若刚中断的 Run 产生了新的等待，旧检查点即使复用了同一调用 ID 也不算匹配。任务 7 明确归还至 WAITING_USER 的原问题仍有效。正常等待和已完成实例不更改。
- [ ] **5. 注入两种中断** `interruptsOnlyOrphans` 一条路径停在 `pauseWorkflow` 后，另一条完成主检查点后再调用启动清理。断言 `assertEquals("INTERRUPTED", orphan.getWorkflowStatus())`、`assertEquals("WAITING", valid.getWorkflowStatus())`、`assertEquals(PlanStatus.STOPPED, interruptedPlan.status())`。再执行一次清理，断言 `assertEquals(previousVersion, retainedPlan.version())`，并验证有效待答仍可领取。
- [ ] **6. 验证通过** 重跑步骤 2。确认新增用例及所选回归用例全部通过。
- [ ] **7. 提交** `git commit -m "fix: 支持同一运行串行绑定实例并释放孤立等待" -- $files`

### Task 9: 通过单节点图独立委派只读子 Agent

**Files**

- 新增 `A/workflow/KnowledgeAnalystGraph.java`
- 修改 `R/agent/ReactAgent.java`、`R/workflow/WorkflowRunner.java`、`R/toolexecutor/ToolBatchExecutor.java`、`M/chat/PendingToolBatch.java`
- 测试 `RT/agent/PlanRuntimeTest.java`、`DT/service/PendingToolBatchCodecTest.java`、`AT/persistence/PersistenceNamingIntegrationTest.java`

**Interfaces**

- Consumes 任务 2 的 `DelegateAgentTool`，任务 7–8 的实例领取及重绑定。`WorkflowNodeContext.runAgent(ReactAgent agent, String instructionTemplate, String outputKey)`。
- Produces `ReactAgent.forNodeWithTools(String name, Set<String> allowed): ReactAgent` 与 `KnowledgeAnalystGraph` 的 `public static WorkflowGraph build(ReactAgent agent)`。`WorkflowRunner.start(RunExecution, StartWorkflowResult)` 和 `resume(RunExecution, String)` 保持原签名。

- [ ] **1. 写失败测试** **PG**。应用集成测试 `resumesAnalystWithoutOpeningDbt` 手动向 `WorkflowRunner` 传入内部图，使用父调用 d1 和内部问题 q1，断言 `assertEquals("d1", paused.getPendingToolCallId())`、`assertEquals("q1", paused.getPendingQuestion().toolCallId())`、`assertEquals(Set.of("search_knowledge","ask_user"), analystToolNames)`。再恢复两次，断言 `assertEquals(firstVisit, resumedVisit)`、`assertEquals(1L, delegateReceiptCount)`、`assertEquals(1, knowledgeCalls.get())`。
- [ ] **2. 验证失败** 运行 `mvn -B -ntp -pl ':app' -am '-Dnaming.db.tests=true' '-Dtest=PlanRuntimeTest,PendingToolBatchCodecTest,WorkflowNodeContextTest,ChatRuntimeTest,PersistenceNamingIntegrationTest' '-Dsurefire.failIfNoSpecifiedTests=false' test`，预期委派断点被当作非法 startWorkFlow 或子层看到主工具。
- [ ] **3. 隔离权限** `forNodeWithTools` 复用 `forNode` 的过滤和原账号约束，再取允许集合的交集。建图时传入 `knowledge-analyst` 和 `Set.of("search_knowledge", "ask_user")`。`KnowledgeAnalystGraph.build` 构造 `agent-knowledge-analyst` 版本 1，`START → analyze → END`。调用 `context.runAgent(analyst, "核对业务口径并返回依据和未解决问题。请处理以下任务。{request}", "result")`。内部图不继承公开工作流定义，不加入 `StartWorkflowTool` 候选。
- [ ] **4. 区分输入和恢复** `WorkflowRunner.start` 对内部图只用 `confirmedRequest` 初始化，公开工作流仍按原路径拼接用户原文。`PendingToolBatch.verifyAgainst` 对带实例暂停仅接受 `delegate_agent` 和 `startWorkFlow`。`ToolBatchExecutor.resume` 在执行前用原调用参数核对目标、已领取实例 ID、图名。与已领取实例不匹配时，在产生副作用前走原有 `ToolScopeChangedException` 归还路径。委派目标只能映射到指定内部图，业务调用不能命中它。沿用原节点访问校验和回执来源。
- [ ] **5. 验证范围与结果** `keepsDelegationPrivate` 在应用测试中断言 `assertFalse(analystPrompt.contains("仅父对话可见"))`、`assertFalse(publicNames.contains("agent-knowledge-analyst"))`。`rejectsMismatchedGraph` 断言 `assertEquals(0, resumedNodeCalls.get())`。无暂停时验证 `assertEquals("口径依据", delegateReceipt.toToolResponse().responseData())`，委派结束时当前 Todo 仍为进行中。
- [ ] **6. 验证通过** 重跑步骤 2。确认新增用例及所选回归用例全部通过。
- [ ] **7. 提交** `git commit -m "feat: 复用工作流断点执行只读分析子 Agent" -- $files`

### Task 10: 解析进度事件并按会话和版本合并

**Files**

- 修改 `F/types.ts`、`F/stream.ts`、`F/conversation.ts`、`F/history.ts`
- 测试 `F/stream.test.ts`、`F/conversation.test.ts`、`F/history.test.ts`

**Interfaces**

- Consumes 任务 3、4、7 的 `plan` JSON 和设计第 6 节示例。现有 `readAgentStream(response, sessionId, onEvent, signal?)` 以及 `mergeHistory(current, snapshot, streamActive)`。
- Produces 导出 `ExecutionPlan`、`PlanTodo`、`PlanStatus`、`TodoStatus`，扩展 `AgentEvent.plan?`、`AssistantMessage.plan?`。`applyPlanUpdate(conversations: Conversation[], sessionId: string, answerId: string, plan: ExecutionPlan): Conversation[]`。

- [ ] **1. 写失败测试** `it("reads a nonterminal plan event")` 将设计中的等待快照拆成两个网络块，跟随终止事件，断言 `expect(events.map(e => e.type)).toEqual(["PLAN_UPDATED","COMPLETED"])`。`it("updates the origin once")` 按 v5、v5、v4、v6 输入，断言 `expect(cards).toHaveLength(1)`、`expect(cards[0].plan?.version).toBe(6)`、`expect(next[1]).toBe(otherSession)`。
- [ ] **2. 验证失败** 运行 `npm --prefix frontend test -- --run src/stream.test.ts src/conversation.test.ts src/history.test.ts`，预期未知事件被拒绝或旧回复无法更新。
- [ ] **3. 扩展解析** TS 字段与任务 1 对齐，`waitingRunId` 和 `note` 可空或缺失。将 `PLAN_UPDATED` 加入事件名校验，保留会话校验和 `status` 原类型。新增共享校验 `isExecutionPlan(value: unknown): value is ExecutionPlan`，放在 `conversation.ts`，用于流事件与历史可选字段。拒绝缺少快照、无效版本、未知状态和缺待答标识的等待事件。流仍以 `COMPLETED / ERROR` 终止。
- [ ] **4. 实现会话级更新** 匹配会话，再按 `planId` 查原助手消息。首次挂到本次 answerId，后续即使原消息已完成也更新它。仅更高版本可以替换，保留原工具、文本与其他计划。`applyAgentEvent` 对计划事件保持单条消息不变，由任务 11 在上层分流。
- [ ] **5. 处理历史竞态** `fetchHistory` 接受无计划历史，`mergeHistory` 保留现有活动流保护。非活动时按相同计划的版本比较，过期历史不能覆盖较新计划或其问题。按 planId 匹配新旧消息，客户端临时消息 ID 与服务端 Run ID 无需相同。
- [ ] **6. 验证乱序和坏数据** `it("preserves the latest question")` 断言 `expect(merged[0].pendingQuestion?.toolCallId).toBe("q2")`、`expect(latest?.version).toBe(6)`。`it("rejects invalid progress")` 对缺失 plan、错误 sessionId 等断言 `await expect(readAgentStream(response,"s",vi.fn())).rejects.toThrow()`。
- [ ] **7. 验证通过** 重跑步骤 2。确认新增用例及所选回归用例全部通过。
- [ ] **8. 提交** `git commit -m "feat: 解析并合并跨轮次计划进度" -- $files`

### Task 11: 展示计划卡片并从当前待答轮次续答

**Files**

- 新增 `F/ExecutionPlanCard.tsx`
- 修改 `F/App.tsx`、`F/styles.css`
- 测试 `F/App.plan.test.tsx`

**Interfaces**

- Consumes 任务 10 的 `applyPlanUpdate` 与 `ExecutionPlan`，任务 7 的 `feedback.waitingRunId`。现有 `AssistantReply`、`send`、`fetchHistory` 和 `activeRequestsBySession`。
- Produces `ExecutionPlanCard({ plan, reviewing }: { plan: ExecutionPlan, reviewing: boolean }): ReactElement`。请求保持 `{sessionId, message, feedback}`，计划待答时 feedback 增加 `waitingRunId`。

- [ ] **1. 写失败测试** 按 `App.navigation.test.tsx` 模拟 API、SSE 和历史。`it("shows the current todo across review turns")` 断言 `expect(await screen.findByText("已完成 1/3")).toBeTruthy()`、`expect(screen.getAllByText("修改并审阅模型")).toHaveLength(1)`。`it("answers the current round")` 断言 `expect(body.feedback).toEqual({toolCallId:"q2", action:"revise", waitingRunId:"run-2"})`，父工具调用 ID 使用 d1 区分。
- [ ] **2. 验证失败** 运行 `npm --prefix frontend test -- --run src/App.plan.test.tsx src/App.navigation.test.tsx src/conversation.test.ts`，预期计划未显示或反馈缺少等待轮次。
- [ ] **3. 接入会话状态** 在 `App.send` 的流回调中先核对当前请求，再对计划事件调用 `applyPlanUpdate` 并返回。不要仅更新正在流式生成的消息。为 `AssistantReply` 增加可选 `reviewing?: boolean`，将当前会话审阅标记传给待答计划卡片，在工具和正文前渲染原消息的计划，隐藏控制工具卡片，保留委派与 Workflow 卡片。
- [ ] **4. 显示真实进度** 使用有序列表和文本标签。按最新数组统计完成数、总数和单独的跳过数，展示目标、步骤标题、note、最终结果及受阻原因。待答时给当前项显示“等待你回答”，审阅时显示“等待你审阅模型草稿”。仅当 `pendingQuestion.kind === "review"` 且计划待答时使用审阅文案。终止原因沿用 Run 提示。问题按钮沿用现有组件。
- [ ] **5. 关联答复** 只在该会话有待答问题且当前计划为 `WAITING_USER` 时，从对应卡片取 waitingRunId。`feedback.toolCallId` 用问题 ID，保留 action 及自由文本行为。旧问题不加新字段。沿用已受理后断线、409 和答复完成后的历史重载，禁止自动重发。
- [ ] **6. 验证恢复** `it("renders skipped and blocked separately")` 断言 `expect(screen.getByText("已跳过")).toBeTruthy()`、`expect(screen.getByText("受阻")).toBeTruthy()`。`it("reloads history without resending")` 断言 `expect(apiFetch).toHaveBeenCalledTimes(1)`、`expect(screen.getAllByText("核对净销售额口径")).toHaveLength(1)`。模拟跳过、受阻、切走再返回和无计划提问，断言 `expect(body.feedback).not.toHaveProperty("waitingRunId")` 仅适用于无计划回复。
- [ ] **7. 验证通过** 重跑步骤 2。运行 `npm --prefix frontend run build`，预期类型检查与 Vite 构建成功。
- [ ] **8. 提交** `git commit -m "feat: 展示计划和当前待答步骤" -- $files`

### Task 12: 注册完整能力并验证从规划到审阅的闭环

**Files**

- 修改 `A/config/ChatConfiguration.java`
- 测试 `AT/config/PlanToolScopeTest.java`、`AT/persistence/PersistenceNamingIntegrationTest.java`、`RT/agent/PlanRuntimeTest.java`

**Interfaces**

- Consumes 前 11 项，现有 `ChatConfiguration.startWorkflowTool(List<AbstractWorkflowDefinition>)` 与 `workflowRunner(ConversationStore, List<AbstractWorkflowDefinition>, Optional<ReactAgent>)`。
- Produces `ChatConfiguration` 新增 `@Bean WriteTodosTool writeTodosTool()` 和 `@Bean DelegateAgentTool delegateAgentTool()`。对外继续使用 `POST /api/chat/stream`、`GET /api/conversations/{sessionId}`，不增加计划接口。

- [ ] **1. 写失败测试** **PG**。`registersOnlyPublicWorkflowNames` 断言 `assertTrue(rootNames.contains("write_todos"))`、`assertFalse(publicSchema.contains("agent-knowledge-analyst"))`。`runsPlanAcrossAnalystAndDbtReview` 沿用现有 `runDbt` 用例的 `ModelInterceptor`、假知识检索和真实会话存储。照已有集成测试用 `GitChangeSetRepository.save` 在隔离会话放入含 `model.sql` 修改的本地 DRAFT，保证保留草稿走真实分支。脚本覆盖建三项计划、子 Agent 提问、答复、同 Run 启动 dbt、两次返工、保留草稿、按用户决定跳过验证、汇总。断言 `assertEquals(1L, distinctPlanCount)`、`assertEquals(PlanStatus.PARTIAL, lastPlan.status())`、`assertEquals(0, commitCalls.get())`、`assertTrue(script.isEmpty())`。
- [ ] **2. 验证失败** 运行 `mvn -B -ntp -pl ':app' -am '-Dnaming.db.tests=true' '-Dtest=PlanToolScopeTest,PlanRuntimeTest,PersistenceNamingIntegrationTest,KnowledgeToolScopeTest,MemoryToolScopeTest' '-Dsurefire.failIfNoSpecifiedTests=false' test`，预期应用尚未注册工具或内部图。
- [ ] **3. 完成装配** 注册两个工具 Bean，让原 `ObjectProvider<AgentTool>` 获取。只在有主 Agent 时将 `KnowledgeAnalystGraph.build(agent)` 追加到运行器图集合。公开定义列表和 dbt 图保持原样。测试脚本通过首个 Run ID 构造后续 planId，每次答复从最新问题和等待快照取标识。
- [ ] **4. 验证恢复与历史** 每次暂停都从 PostgreSQL 重新读取，重新构造运行时再答复。测试一次子问题、两次审阅返工、最后保留草稿。对比最后 SSE 和历史中的 plan，断言 `assertEquals(lastPlan, historyPlan)`、`assertEquals(1L, delegateReceipts)`、`assertEquals(1L, workflowReceipts)`、`assertEquals(LongStream.rangeClosed(1, 12).boxed().toList(), versions)`。预期 v1 创建，v2–3 子层等待和恢复，v4 切换到模型修改，v5–10 三次等待和恢复，v11 同时完成修改项、跳过验证项，v12 汇总。确认主对话看到了取消验证项的决定，节点原有开发计划未被覆盖。只比较委派调用及业务调用各自的最终回执数。
- [ ] **5. 验证分工边界** `doesNotEscalateDraftAuthority` 用受控图和脚本回执分别模拟保留草稿、UNKNOWN 后查询原提交、REJECTED、COMMITTED 及父模型失败。检查主提示保留原授权语句，`assertEquals(1, submitAttempts.get())` 用于已批准并查询结果的路径，拒绝后禁止重提。另测用户明确提交已有草稿时可见原工具、普通问答和只讨论方案时 `assertTrue(planEvents.isEmpty())`。脚本验证状态和调用，模型语义判断另行评估。
- [ ] **6. 验证通过** 重跑步骤 2。再运行 `mvn -B -ntp test '-Dnaming.db.tests=true'`、`npm --prefix frontend test -- --run`、`npm --prefix frontend run build` 和 `git diff --check`。预期后端 BUILD SUCCESS，PG 用例实际执行且无失败，前端测试和构建成功，无空白错误。
- [ ] **7. 提交** `git commit -m "feat: 启用主 Agent 计划执行和独立委派" -- $files`
