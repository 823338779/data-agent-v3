# 简化聊天和工作流的运行状态 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 将 `AgentState` 精简到四个字段，删除九个状态包装类型，保留聊天、工具和工作流的现有行为。

**Architecture:** 一次请求用一个 `RunExecution`。聊天和节点分别持有独立的 `AgentState`，工作流实例用 `WorkflowSnapshot` 保存进度和版本。工具与扩展属性按次创建，工作流交接用返回值。

**Tech Stack:** Java 17 源码、Spring Boot 4.2.0、Spring AI 2.1.0、Lombok、Reactor、MyBatis-Plus、Fastjson2、PostgreSQL、JUnit Jupiter、Maven。

**Spec:** [运行状态设计](../specs/2026-12-13-runtime-state-design.md)（`docs/superpowers/specs/2026-12-13-runtime-state-design.md`，`8c7fa31`）。执行时同时阅读设计和计划。

## Global Constraints

- `AgentState` 只保留 `messages`、`businessData`、`pendingToolBatch`、`agentIteration`。保留 `RunExecution.modelIteration`、工具键 `modelIteration`、JSON 键 `iterations`。单个 Agent 最多调用模型 100 次。
- 不改数据库、JSON 键、HTTP/SSE、提示词、工作流定义、工具权限或记忆规则。不新增依赖、状态类、通用 Map 包装或兼容旧 Java 签名的适配层。
- 保留受理、答复领取、每次回执、工作流提交和终态的事务边界。凭据、临时属性、工具实例和事件均不落入状态快照。
- 按 `AGENTS.md` 使用显式 Java 类型。除目标类的静态 Builder 外不使用内部类，测试同样遵守。共享数据归 `model`，Entity 保留在 `persistence`，执行逻辑归对应业务模块。

## Review Focus

1. 同批 `ask_user → startWorkFlow → echo` 跨 Run 恢复，交接一次，尾部只记跳过，回执指回原请求（任务 1）。
2. 两个账号并发使用同一个 Agent，目录与检索片段隔离，续答不复用上一轮的工具实例（任务 2）。
3. 回执内嵌的媒体字节和元数据被修改后，已保存消息及待答前缀保持原值（任务 3）。
4. 第 100 次模型调用暂停，恢复后只补允许的回执，不调用第 101 次模型。返工进入新访问时计数归零（任务 4）。
5. 旧版本重复提交或答复过期，已提交的进度不被覆盖，失败的受理不启动模型（任务 5、6）。

---

## 文件与验证约定

文件按任务列出，花括号内各项代表同级独立文件。`M/`、`T/`、`P/`、`R/`、`A/` 分别展开为 `backend/<模块>/src/main/java/com/dataagent/<模块>/`，模块依次为 `model`、`tool`、`persistence`、`runtime`、`app`。`Rt/` 等在相同路径中把 `main` 换为 `test`。所有测试沿用现有类。

在仓库根目录用 PowerShell 执行。基线 `3eba2f1` 执行 `mvn -o -B -ntp -pl backend/app -am test`，152 通过，12 个数据库用例默认跳过，0 失败，0 错误。

```powershell
$target = @('-B','-ntp','-pl','backend/app','-am','-Dsurefire.failIfNoSpecifiedTests=false')
$db = @('-Dnaming.db.tests=true','-Dtest=PersistenceNamingIntegrationTest')
```

每项先写测试并执行该项命令，核对指定断言失败或新签名尚不存在。改完再执行同一命令，检查目标测试确实执行，零失败、零错误、零跳过。`mvn @target @db test` 使用专用库的 `NAMING_TEST_JDBC_URL`、`NAMING_TEST_DB_USER`、`NAMING_TEST_DB_PASSWORD` 和测试自建的随机 schema。没有连接时标明数据库未验证，继续其余测试。每项只提交自己修改的文件，按 Files 展开为 `$files`，执行 `git add -- $files`、`git diff --cached --check -- $files`、`git commit -m "<该项提交说明>" -- $files`。同文件存在他人修改时仅暂存并提交自己的改动块。

### Task 1: 工作流交接改为返回值

**Files**
- 修改 `M/agent/AgentState.java`、`R/agent/{ReactAgent,ChatRuntime}.java`、`R/toolexecutor/ToolBatchExecutor.java`、`R/hook/Hook.java`、`R/workflow/{WorkflowRunner,WorkflowNodeContext}.java`。
- 测试 `Rt/agent/{ChatRuntimeTest,AgentExtensionsTest,RecordingHook}.java`。

**Interfaces**
- 沿用 `WorkflowHandoff(WorkflowHandoffResult request, int assistantMessageSequence, List<ToolCall> calls, List<ToolResultPart> receipts)`。
- `WorkflowHandoff ReactAgent.run(RunExecution run, AgentState state, String agentInput, UserAnswer answer)`。直接使用 `void Hook.afterAgent(AgentState state, WorkflowHandoff handoff)`。
- `void WorkflowRunner.start(RunExecution run, String userInput, AgentState chat, WorkflowHandoff handoff)`。`AgentState` 轮次用 `int getAgentIteration()`、`void setAgentIteration(int)`，其余保留字段沿用原方法。

- [ ] **1.1** 在 `ChatRuntimeTest` 添加 `resumedBatchHandsOffOnce`。复用 demo 工具，图只有一个节点将 `result` 设为“完成”。模型仅返回一次 `batch(ask(), start, echo("tail"))`，其中 `start` 沿用已有交接测试，用 `StartWorkflowTool.NAME`，ID 为 `start`。r1 提问，r2 答“继续”。再直接调用 `agent.run` 覆盖返回值，使用单独用例 `returnsHandoffAfterInsertingReceipts`，给模型 `start` 和 `tail` 两个调用。

```java
// resumedBatchHandsOffOnce
assertEquals(1, model.requests.size());
assertEquals(List.of("assistant/1/1", "finish/2/1", "ask/1/0/r1/1", "start/2/0/r1/1", "tail/3/0/r1/1", "finish/4/0"), store.writes);
assertEquals(1, events.stream().filter(e -> e.getEventType() == AgentEventType.TOOL_SKIPPED).count());
// returnsHandoffAfterInsertingReceipts
WorkflowHandoff handoff = agent.run(run, state, "开始", null);
assertEquals("demo", handoff.request().workflowName());
assertEquals(2, ((ToolResponseMessage) state.messages().get(state.messages().size() - 1)).getResults().size());
assertEquals(1, state.getAgentIteration());
```

- [ ] **1.2** 运行 `mvn @target '-Dtest=ChatRuntimeTest,AgentExtensionsTest,MemoryBatchTest' test`，先确认 `run` 仍返回 void。
- [ ] **1.3** `ToolBatchExecutor.execute`、`resume`、`executeRemaining` 保留参数，返回 `WorkflowHandoff`。遇提问设断点并返回 null，交接时先保留原批次全部回执、来源和跳过标记，插入工具消息后才返回交接对象。无交接返回 null。
- [ ] **1.4** `ReactAgent.react` 也返回交接对象。先处理恢复结果，再执行后续模型循环。交接或再次暂停就退出，成功退出都执行一次逆序 `afterAgent`。`ChatRuntime` 直接把结果交给 `WorkflowRunner`。删除 `workflowHandoff` 字段，替换所有 Agent 轮次访问，保留 Run 轮次。同步调整 Hook 注释、记录器和测试。
- [ ] **1.5** 重跑 1.2，核对原有首次交接、暂停和普通完成均通过。提交 `refactor: 用返回值传递工作流交接并区分 Agent 轮次`。

### Task 2: 移除 AgentRunContext，按次解析工具

**Files**
- 删除 `M/agent/AgentRunContext.java`。修改 `M/tool/AgentTool.java`、`T/AbstractTool.java`、`T/git/GitToolContext.java`、`A/workflow/DbtModelingWorkflow.java`（只迁移常量）。
- 修改 `R/agent/{ReactAgent,ModelStreamCaller}.java`、`R/hook/{Hook,AgentHooks}.java`、`R/interceptor/{ModelInterceptor,ToolInterceptor}.java`、`R/prompt/{ConversationSummarizer,KnowledgeContext,MemoryContextHook,SkillCatalogInterceptor}.java`、`R/toolexecutor/{ToolBatchExecutor,ToolExecutor}.java`。
- 测试 `Tt/ToolSchemaContractTest.java`、`Rt/agent/{AgentExtensionsTest,RecordingHook,ChatRuntimeTest}.java`、`Rt/prompt/{AgentPromptTest,ConversationSummarizerTest}.java`、`At/config/{KnowledgeToolScopeTest,MemoryToolScopeTest}.java`、`At/sandbox/SandboxServiceTest.java`、`At/persistence/PersistenceNamingIntegrationTest.java`。

**Interfaces**
- 沿用任务 1 的 `ReactAgent.run`。下列签名中 `tools` 是 `Map<String,AgentTool>`，`attributes` 是 `Map<String,Object>`，`options` 是 `ToolCallingChatOptions`。`next` 保留原函数类型。
- Hook 返回 void。`beforeAgent(AccountIdentity identity, String sessionId, tools, String agentInput, UserAnswer answer, attributes)`、`afterAgent(AgentState state, WorkflowHandoff handoff)`、`beforeModel(AccountIdentity identity, AgentState state, options)`、`afterModel(AgentState state)`。工具前后和错误回调只将原首参换为 `AgentState state`，`AgentHooks.onError` 同步。
- `Flux<ChatResponse> interceptModel(AccountIdentity identity, AgentState state, tools, attributes, Prompt prompt, next)`。`ToolExecutionResult interceptToolCall(AgentState state, ToolCall call, next)`。
- `ToolCallingChatOptions ModelStreamCaller.options(RunExecution run, String agentName, tools)`、`ModelCallResult call(RunExecution run, AgentState state, tools, attributes, options)`。`ToolBatchExecutor(RunExecution run, AgentState state, tools, ToolExecutor executor)`，`WorkflowHandoff resume(options, UserAnswer answer)`。`ToolExecutionResult ToolExecutor.invoke(AgentState state, AgentTool tool, ToolCall call, ToolContext toolContext)`。

- [ ] **2.1** 扩展 `ChatRuntimeTest.resumesAfterTheQuestionAndLinksReceiptsToTheOriginalBatch`，让模型拦截器按调用记录 `tools.get(SearchKnowledgeTool.NAME)` 与局部属性引用到 `searchTools` 和 `visits`。并发用例沿用 `KnowledgeToolScopeTest`，让检索器返回包含各自用户 ID 的唯一片段，将原来的系统指令全等断言改成 `assertTrue(instructions.startsWith("规则"))`，用 `prompt.getInstructions().get(0).getText()` 取得 `instructions`，同时核对账号隔离。

```java
assertNotSame(searchTools.get(0), searchTools.get(1));
assertNotSame(visits.get(0), visits.get(1));
assertFalse(visits.get(1).containsKey("rag.initialHits"));
assertEquals(List.of("开始"), knowledgeQueries);
// concurrentAccountsGetIndependentKnowledgeBaseChoicesOnTheSameAgent
assertTrue(instructions.contains(identity.userId().toString()));
assertFalse(instructions.contains(other.toString()));
```

- [ ] **2.2** 运行 `mvn @target '-Dtest=AgentExtensionsTest,ChatRuntimeTest,MemoryBatchTest,AgentPromptTest,ConversationSummarizerTest,ToolSchemaContractTest,KnowledgeToolScopeTest,MemoryToolScopeTest,SandboxServiceTest' test`，确认拦截器参数尚不匹配。
- [ ] **2.3** 在 `ReactAgent.run` 解析一次受限工具表并创建本次属性表。按上表改 Hook、拦截器和实现。绑定账号、填充目录后再构造模型选项。`ModelStreamCaller` 使用 `run::textDelta`，继续用原工具表限制拦截器的实际工具范围。`ToolBatchExecutor` 按原调用名取工具，恢复时用原范围与当前权限校验，旧记忆确认处理不变。
- [ ] **2.4** 六个键 `SESSION_ID/RUN_ID/AGENT_NAME/MODEL_ITERATION/ASSISTANT_MESSAGE_SEQUENCE/TOOL_CALL_ID` 原值移至 `AgentTool`。迁移测试 lambda 和直接调用。在 `ChatRuntimeTest` 注册现有 `RecordingHook`，用其 `beforeAgent` 记录答复（允许 null）。以记录值、局部属性和实际状态代替原先保存的上下文，检查恢复时没有首次检索片段。保留目录与标签 Schema、同次工具复用和逆序错误回调检查，删除旧上下文。
- [ ] **2.5** 重跑 2.2 和数据库组。提交 `refactor: 按 Agent 调用共享工具与扩展属性`。

### Task 3: 聊天直接读写 AgentState

**Files**
- 删除 `M/persistence/{Checkpoint,CheckpointState,AgentExecutionState}.java`。修改 `M/persistence/RunStartContext.java`、`P/service/ChatCheckpointPersistenceService.java`、`A/PostgresConversationStore.java`、`R/helper/ConversationTranscript.java`、`R/persistence/ConversationStore.java`、`R/agent/ChatRuntime.java`、`R/workflow/WorkflowRunner.java`。
- 测试 `Rt/helper/ConversationTranscriptStateTest.java`、`Rt/agent/{RecordingConversationStore,ChatRuntimeTest,MemoryBatchTest,AgentExtensionsTest}.java`、`At/persistence/PersistenceNamingIntegrationTest.java`。

**Interfaces**
- `static AgentState ConversationTranscript.copyState(AgentState source)` 复制四个字段。`static AgentState copyChatState(AgentState source)` 另将计数归零。删除 `checkpoint` 与 `restoreState`。
- `ChatCheckpointPersistenceService` 提供 `Optional<ChatCheckpointEntity> getLatestCompleted(UUID userId, String sessionId)`、`AgentState decode(ChatCheckpointEntity row)`、`void put(UUID userId, String sessionId, String runId, AgentState state)`。
- `ConversationStore.finishCompleted`、`finishWorkflow` 及其实现的 `CheckpointState` 参数原位替换为 `AgentState`。`RunStartContext` 暂用 `(String runId, AgentState chatState, WorkflowBinding workflow)`，保留 Lombok getter，删除恢复标志，使用 `getChatState()` 和 `getWorkflow()`。`WorkflowRunner.resume` 的最后一个参数改为 `AgentState previous`。

- [ ] **3.1** 将 `ConversationTranscriptStateTest` 原有两个深复制用例迁到新 API。新增 `pendingReceiptMediaIsIndependent`。给计数 7 的状态设置待答批次，已完成前缀包含带 `MediaPart` 的错误回执，媒体原始字节为 `{1,2}`。将原回执的媒体首字节改为 9 后检验副本。`ChatRuntimeTest.restoredEmptyChatDoesNotReinsertSystemPrompt` 恢复空消息状态后提问，模型回复“完成”，直接检查保存的历史。

```java
AgentState copy = ConversationTranscript.copyState(source);
assertEquals(7, copy.getAgentIteration());
assertEquals(0, ConversationTranscript.copyChatState(source).getAgentIteration());
((byte[]) originalMedia.media().getData())[0] = 9;
ToolResultPart saved = copy.getPendingToolBatch().completedReceipts().get(0);
assertTrue(saved.isError());
assertArrayEquals(new byte[]{1, 2}, (byte[]) ((MediaPart) saved.content().get(0)).media().getData());
// restoredEmptyChatDoesNotReinsertSystemPrompt
assertEquals(List.of("继续", "完成"), store.checkpoint.messages().stream().map(Message::getText).toList());
```

- [ ] **3.2** 运行 `mvn @target '-Dtest=ConversationTranscriptStateTest,ChatRuntimeTest,ConversationSummarizerTest,MemoryBatchTest,AgentExtensionsTest' test`，确认缺少 `copyState`。
- [ ] **3.3** 复用 `copyMessages/copyParts/copyValues`，为已完成回执递归复制内容，保留属性、错误标志、媒体、原 Run/序号、工具范围和旧记忆快照。测试存储写入和下一轮读出各复制一次。生产存储每次读取新解码、写入立即编码，避免额外往返复制。
- [ ] **3.4** 保留已完成 Run 过滤及倒序查询。只读写 `model_messages/pending_question/business_data`。`PostgresConversationStore.begin` 用上一条 Entity 的 `getRunId()` 和 `AgentState closeClaimedQuestion(AgentState state, String answer)` 写备用副本。只对副本清除批次、在原助手后补回执，未确认项保留“执行结果未确认，不自动重试”。历史查问题解码状态，工作流直接答复关联只取原 ID。
- [ ] **3.5** 聊天首次、恢复分别使用 null 和独立状态，不再看消息数。交接时复制聊天状态，工作流恢复时追加答复，完成只追加公开问题或结果，聊天侧清空批次。同步迁移所有构造器、断言和 `latestState` 助手。已有的 `chatReplyPreservesCompletedReceiptsWhenClosingClaimedQuestion` 必须继续验证原批次、Hook 消息位置和错误前缀。
- [ ] **3.6** 重跑 3.2 和数据库组。提交 `refactor: 直接读写聊天状态并隔离待答副本`。

### Task 4: 节点复用 AgentState，统一旧断点解码

**Files**
- 删除 `M/workflow/WorkflowReactState.java`、`M/persistence/RestoredToolBatch.java`。修改 `M/workflow/WorkflowSnapshot.java`、`P/service/{CheckpointJsonCodec,ChatCheckpointPersistenceService,WorkflowInstanceStore}.java`、`R/workflow/{WorkflowNodeContext,WorkflowGraph,WorkflowRunner}.java`、`A/PostgresConversationStore.java`。
- 测试 `Pt/service/PendingToolBatchCodecTest.java`、`Rt/workflow/WorkflowNodeContextTest.java`、`Rt/agent/{ChatRuntimeTest,RecordingConversationStore}.java`、`At/persistence/PersistenceNamingIntegrationTest.java`。

**Interfaces**
- 使用任务 3 的 `copyState(AgentState)` 和任务 1 的 `AgentState.getAgentIteration()`。`WorkflowSnapshot` 暂保留前四个字段 `String workflowName, int definitionVersion, String nodeId, String nodeVisitId`，其后为 `AgentState nodeState, String activeAgentName, String activeVisitId, PendingQuestion directQuestion, UserAnswer answer`。保留 `start`、`withAnswer(UserAnswer)`、`businessData()`、`pendingQuestion()`。`businessData()` 委托给 `nodeState.getBusinessData()`，`pendingQuestion()` 在活动 Agent 存在时读批次，否则读 `directQuestion`。节点工作副本上的字段按需更新，已提交快照只读。
- `CheckpointJsonCodec` 提供 `static void restorePendingBatch(AgentState state, JSONObject stored)` 和 `static void restoreLegacyPending(AgentState state, PendingQuestion question)`。用 `replaceMessages` 更新规范化后的消息，批次写入同一对象。
- `WorkflowNodeContext` 只保存 `RunExecution run` 和工作副本 `WorkflowSnapshot snapshot`。保留节点 API，`WorkflowSnapshot waiting()` 返回工作副本。

- [ ] **4.1** `PendingToolBatchCodecTest` 用 `new AgentState(messages)` 测试原有新旧样例，增加 `nodeStateKeepsLegacyKeys`。`ChatRuntimeTest.pausedAtLimitOnlyFinishesReceipts` 将原工作流暂停测试中已保存的节点计数设为 100 再续答。`WorkflowNodeContextTest.revisitStartsWithoutOldExecution` 用返回同名节点的边测试独立访问。

```java
assertEquals(Set.of("node","visitId","data","activeReact","pending","answer"), json.keySet());
assertEquals(Set.of("visitId","agentName","iterations","messages","pendingBatch"), json.getJSONObject("activeReact").keySet());
assertEquals(decoded.nodeState().pendingQuestion(), decoded.pendingQuestion());
assertNull(decoded.directQuestion());
// pausedAtLimitOnlyFinishesReceipts
assertEquals(requestsBeforeResume, model.requests.size());
assertEquals(ConversationRunStatus.ITERATION_LIMIT, store.status);
assertEquals(1, store.writes.stream().filter(w -> w.startsWith("ask/")).count());
// revisitStartsWithoutOldExecution
assertNotEquals(previous.nodeVisitId(), next.nodeVisitId());
assertEquals(0, next.nodeState().getAgentIteration());
assertTrue(next.nodeState().messages().isEmpty());
assertEquals("保留", next.businessData().get("spec"));
```

- [ ] **4.2** 补 `ChatRuntimeTest.mismatchedVisitDoesNotResume` 和 `scopeFailurePreservesOriginalQuestion`。前者只改活动访问 ID，后者让续答节点移除批次尾部的 `echo`。两者都断言 `assertEquals(requestsBeforeResume, model.requests.size())` 和 `assertEquals(ConversationRunStatus.FAILED, store.status)`。后一例还应断言 `assertEquals(original, store.workflow.pendingQuestion())`、`assertNull(store.workflow.answer())`。
- [ ] **4.3** 运行 `mvn @target '-Dtest=PendingToolBatchCodecTest,WorkflowNodeContextTest,ChatRuntimeTest,MemoryBatchTest' test`，确认缺少 `nodeState()`。
- [ ] **4.4** 调整两个存储的解码。节点有 `activeReact` 时还原消息、轮次和批次，缺 `pendingBatch` 用顶层问题及旧 metadata。只有直接提问才设 `directQuestion`。写回顶层 `pending` 使用 `pendingQuestion()`。保留 `visitId` 和 `activeReact.visitId` 两个来源。保留旧 memory 工具名转换、已执行前缀和跨轮跳过标记。权限列表严格区分 null 和空集合。
- [ ] **4.5** 在节点入口深复制工作状态。首次调用按原模板渲染，恢复前核对 Agent 名称及访问 ID，答复只消费一次，保留待答批次至 `resume` 处理。暂停写活动标识，完成后写输出键并清除活动标识，新访问只继承业务数据。代码提问仍消费原问题。领取时只校正解码所得批次的来源序号。工具范围变化时用未被节点修改的快照归还原问题。测试存储的 `rejectWorkflowResume` 保存 `current.snapshot().withAnswer(null)`，并按原逻辑置 FAILED。
- [ ] **4.6** 重跑 4.3 和数据库组，提交 `refactor: 用节点状态恢复工作流工具批次`。

### Task 5: 合并工作流绑定与快照

**Files**
- 删除 `M/workflow/WorkflowBinding.java`。修改 `M/workflow/WorkflowSnapshot.java`、`M/persistence/RunStartContext.java`、`P/service/WorkflowInstanceStore.java`、`A/PostgresConversationStore.java`、`R/persistence/ConversationStore.java`、`R/workflow/{WorkflowGraph,WorkflowRunner,WorkflowNodeContext}.java`。
- 测试 `Pt/service/PendingToolBatchCodecTest.java`、`Rt/agent/{ChatRuntimeTest,MemoryBatchTest,RecordingConversationStore}.java`、`Rt/workflow/WorkflowNodeContextTest.java`、`At/persistence/PersistenceNamingIntegrationTest.java`。

**Interfaces**
- 任务 4 的快照字段前增加 `String instanceId, long instanceVersion`。`WorkflowSnapshot.start(String workflowName, int definitionVersion, String firstNodeId, Map<String,Object> businessData)` 生成实例 ID 和首次访问 ID，版本 0。`WorkflowSnapshot nextNode(String nodeId, Map<String,Object> businessData)` 保留实例、定义和版本，只更新节点、访问 ID 及业务数据。`WorkflowSnapshot withVersion(long version)` 返回提交后的新版本。
- `static WorkflowSnapshot WorkflowInstanceStore.decodeSnapshot(String instanceId, long instanceVersion, String workflowName, int definitionVersion, String workflowSnapshotJson)`。存储、执行器和暂存的 `RunStartContext` 中 `WorkflowBinding` 全部原位替换为 `WorkflowSnapshot`，包括泛型、入参和返回值，移除 `.snapshot()`。`current` 和 `next` 保持两个独立参数。

- [ ] **5.1** 在 `WorkflowNodeContextTest` 的返工用例断言 `assertEquals(previous.instanceId(), next.instanceId())`、`assertEquals(previous.instanceVersion(), next.instanceVersion())`。在 `PersistenceNamingIntegrationTest` 添加 `staleWorkflowCannotOverwriteAdvancedNode`，沿用现有工作流启动夹具。以旧版本再次推进到另一个节点，验证第一次提交仍有效。

```java
assertEquals(0L, current.instanceVersion());
WorkflowSnapshot saved = store.advanceWorkflow(owner, runId, current, current.nextNode("review", Map.of()));
assertEquals(1L, saved.instanceVersion());
assertThrows(IllegalStateException.class, () -> store.advanceWorkflow(owner, runId, current, current.nextNode("draft", Map.of())));
WorkflowInstanceEntity row = bean(WorkflowInstanceStore.class).getById(current.instanceId());
assertEquals(1L, row.getInstanceVersion().longValue());
assertEquals("review", JSON.parseObject(row.getWorkflowSnapshotJson()).getString("node"));
```

- [ ] **5.2** 运行 4.3 和数据库组，确认新增实例访问器尚不存在。
- [ ] **5.3** `WorkflowGraph.step` 推进时调用 `nextNode`，暂停不换访问 ID。仅从实例列解码 ID、实例版本和定义版本，JSON 保持原样。`start` 使用传入 ID。`claim` 保留行锁、账号、会话、实例、版本和 WAITING 条件。`saveSnapshot` 使用 current 的实例和旧版本、当前账号和 Run、定义名与定义版本及 RUNNING 条件。命中单行后版本才加一，成功返回后再替换 current。
- [ ] **5.4** 测试存储从版本 0 开始模拟提交。节点推进及重新暂停沿用当前实例 ID 和版本，测试夹具也按同一规则构造。保留 `workflowRepliesKeepOriginalRunAndCorrectedSequenceAcrossTwoClaims` 的来源序号 5 和原 Run 断言，两次领取后的版本分别断言 `assertEquals(2L, second.instanceVersion())`、`assertEquals(4L, third.instanceVersion())`。重跑 5.2，提交 `refactor: 工作流快照直接携带实例标识与版本`。

### Task 6: 受理事务直接返回 RunExecution

**Files**
- 删除 `M/chat/AdmittedRun.java`、`M/persistence/RunStartContext.java`。修改 `A/api/ChatService.java`、`A/PostgresConversationStore.java`、`R/agent/{ChatRuntime,RunExecution}.java`、`R/workflow/WorkflowRunner.java`。
- 测试 `Rt/agent/{ChatRuntimeTest,AgentExtensionsTest,MemoryBatchTest}.java`、`At/persistence/PersistenceNamingIntegrationTest.java`。

**Interfaces**
- 保留 `RunExecution(AccountIdentity identity, String sessionId, String runId, Map<String,Object> toolContext, Consumer<AgentEvent> events, ConversationStore store)`。增加 `AgentState chatState()`、`WorkflowSnapshot workflow()`、`void restore(AgentState chatState, WorkflowSnapshot workflow)`、`void started()`、`void finishCompleted(AssistantMessage visible)`。用 `void enterWorkflow(WorkflowSnapshot workflow, int nextSequence, int modelIteration)` 及 `void advanceWorkflow(WorkflowSnapshot saved)` 管理已提交快照。`inWorkflow()` 从 `workflow != null` 派生。
- `void PostgresConversationStore.begin(RunExecution run, UserMessage question, QuestionReply reply)`。`ChatRuntime(Optional<ReactAgent> chatAgent, WorkflowRunner workflows)`、`void ChatRuntime.run(RunExecution run, String userInput, QuestionReply reply)`。`WorkflowRunner` 入口为 `void start(RunExecution run, String userInput, WorkflowHandoff handoff)` 和 `void resume(RunExecution run, String answerText)`，内部 `void drive(RunExecution run)` 使用任务 5 的快照。

- [ ] **6.1** 在 `ChatRuntimeTest` 将 `chat` 助手改为每次构造新 Run，恢复时用独立副本。保留首次系统指令、空快照、事件顺序、流式失败、聊天续答第 0 轮和节点续答第 1 轮的断言。补 `directQuestionReservesFirstReceipt`，代码节点用 `askHuman` 暂停，领取后直接结束，断言 `assertEquals("finish/2/1", store.writes.get(store.writes.size() - 1))`。
- [ ] **6.2** 在 `PersistenceNamingIntegrationTest` 添加 `streamRunsOnlyAfterSuccessfulAdmission`。通过 `AccountService.register` 创建带仓库配置的测试账号，使用现有 `memoryRuntime`、注入的存储和 `TransactionTemplate` 构造 `ChatService`。拦截模型时在后台线程断言 `assertTrue(runs.hasActive(owner.userId(), session))`，计数并只回复“完成”。另一个新会话传过期回复使受理回滚。

```java
List<AgentEvent> events = service.stream(owner, new ChatRequest(session, "开始")).collectList().block(Duration.ofSeconds(10));
assertEquals(AgentEventType.STARTED, events.get(0).getEventType());
assertEquals(AgentEventType.COMPLETED, events.get(events.size() - 1).getEventType());
assertFalse(runs.hasActive(owner.userId(), session));
assertThrows(StaleQuestionReplyException.class, () -> service.stream(owner, new ChatRequest(other, "继续", new QuestionReply("old", null))));
assertTrue(store.snapshot(owner, other).isEmpty());
assertEquals(1, calls.get());
```

- [ ] **6.3** 运行 `mvn @target '-Dtest=ChatRuntimeTest,AgentExtensionsTest,MemoryBatchTest,WorkflowNodeContextTest' test`，先确认缺少新入口。
- [ ] **6.4** `ChatService.stream` 在原事务前建事件流，事务内锁账号、获取工具凭据、生成一次 UUID、构造 Run 并调用 `begin`。使用注入的事务代理。`begin` 沿用原锁、过期校验、登记、领取和历史写入顺序，末尾调用 `restore`。事务返回 Run 后才调度，后台 finally 关闭事件流。集成测试的受理助手同步构造 Run 并传给真实代理。
- [ ] **6.5** `ChatRuntime` 先调用 `started`，优先恢复工作流。首次聊天才创建带系统指令的状态，用 `restore(state, null)` 交给 Run。普通完成由 Run 先写终态再发模型完成和最终事件。工作流启动成功后安装聊天副本和已提交快照，保留原回执事件顺序。续答追加用户消息，直接提问从序号 2 开始，Agent 提问从 1 开始。推进成功才替换快照，失败分支仍用最近提交的版本。工作流接管后禁止聊天再次提交终态。
- [ ] **6.6** 重跑 6.3，执行下列全量验证及数据库组（数据库组仅在专用库就绪后执行）。核对构建成功，未跳过的用例全通过，数据库组单独报告。两个搜索都应无匹配（退出码 1），逐项比对设计的测试矩阵，并检查 `AgentState.java` 仅四个实例字段。提交 `refactor: 受理和执行共用同一个 RunExecution`。

```powershell
mvn -B -ntp -pl backend/app -am clean test
mvn @target @db test
rg -n '\b(AdmittedRun|RunStartContext|AgentRunContext|Checkpoint|CheckpointState|AgentExecutionState|RestoredToolBatch|WorkflowBinding|WorkflowReactState)\b' backend -g '*.java'
rg -n 'getWorkflowHandoff|setWorkflowHandoff|checkpointRestored|\.executionState\(' backend -g '*.java'
```
