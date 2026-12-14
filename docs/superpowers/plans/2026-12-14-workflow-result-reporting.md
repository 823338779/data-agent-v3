# 工作流解耦与外层串行续跑 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 让工作流只处理自身节点，完成后由原 Agent 从同一批次的下一项串行继续，最后汇报完整业务结果。

**Architecture:** `ToolBatchExecutor` 管理回执前缀，`ChatRuntime` 管理实例交接与聊天终态，`WorkflowRunner` 只推进指定实例。聊天断点只引用工作流 ID，业务结果随实例提交。外层恢复后先完成原批次，再将结果和汇报 Skill 加入临时模型请求。

**Tech Stack:** Java 17、Spring Boot 4.2.0、Spring AI 2.1.0、Reactor、MyBatis-Plus、Fastjson2、PostgreSQL、JUnit Jupiter、Maven Wrapper 3.9.16、React 19、TypeScript、Vitest。

**Spec:** [同批工具串行执行，工作流结束后由调用 Agent 续跑](../specs/2026-12-14-workflow-result-reporting-design.md)（`docs/superpowers/specs/2026-12-14-workflow-result-reporting-design.md`，`adebb29`）。执行前同时阅读设计、计划和仓库 `AGENTS.md`。

## Global Constraints

- 每个 Agent 内部按原顺序串行执行工具。遇到提问暂停整批。工作流到达 END 并提交结果后，外层才可以执行后续工具。
- 工作流侧不接收 `WorkflowHandoff`、外层批次、剩余调用、回执列表或恢复函数。节点接口不暴露 `chatState()`。不实现 `ParallelAgent`、工具线程池或后台复工。
- `startWorkFlow` 只有一条「工作流已启动」回执。独立业务结果不占用工具回执。只有外层发最终答复，每次 Run 只发一次终态。
- 保留单会话一个活动 Run、一个活动实例、版本和执行权检查。沿用 `chat_checkpoint.pending_question` 与 `workflow_instance.checkpoint`，不新增表、依赖或 SSE 事件类型。
- `AgentState` 保持四个字段。单 Agent 最多 100 次推理。同一 Run 切换作用域不清零，跨 Run 聊天重新计数，同一节点访问延续计数。
- 禁止防御性编程。生产和测试 Java 均显式声明类型，禁止 `var`，除目标类静态 Builder 外禁止内部类、匿名类和嵌套类型。纯数据放 `backend/model` 对应域，Entity 留在 `persistence`，业务逻辑放负责模块。
- 测试使用 Git 与模型替身及独立测试数据。冲突只跳过当前调用，技术失败终止本轮，禁止自动重放未确认的操作。

## Review Focus

1. 唯一工具是 `startWorkFlow` 时，回执已齐但实例未完成，外层不得提前推理（任务 7）。
2. 实例已完成，外层回执事务失败或进程中断，新请求不能重复执行写入，也不能改写已完成实例（任务 8）。
3. 外层和节点都生成 `ask-1`，旧页面的回答不能被新问题消费（任务 9）。
4. W1 与 W2 同名，W2 跨 Run 等待，恢复后两份结果按实例顺序交付且不串入新任务（任务 4、7）。
5. `git_commit` 排在建模工作流之前，当时没有修改集 ID，也要拒绝冲突提交，保留其余查询（任务 5、7）。

---

## 文件分工与顺序

| 交付 | 文件入口与职责 |
| --- | --- |
| 1 工作流边界 | `runtime/agent/AgentRun` 限制节点可用能力，`runtime/workflow/WorkflowRunner` 只选图、建图输入和推进。可在这里单独验收解耦 |
| 2 断点 | `model/chat/PendingToolBatch`、`CheckpointJsonCodec`、`ConversationTranscript` 保持原序及旧快照可读 |
| 3 交付内容 | `model/workflow` 定义交付对象，`app/workflow` 产出 dbt 事实，`WorkflowGraph` 声明输出 |
| 4 持久化 | `ConversationStore`、`PostgresConversationStore`、`WorkflowInstanceStore` 分开等待、完成及结果读取 |
| 5 审阅冲突 | `app/workflow` 判定业务冲突，`runtime/toolexecutor` 在当前调用位置执行判定 |
| 6 请求与技能 | `runtime/prompt` 和 `skills/workflow-result-reporting/SKILL.md` 生成一次性汇报上下文 |
| 7 续跑 | `ChatRuntime` 和 `ReactAgent` 使用前述接口，`ToolBatchExecutor` 恢复前缀，切换旧跳过行为 |
| 8 异常收尾 | `PostgresConversationStore.begin` 处理领取失败、旧实例与重新受理 |
| 9 公开投影 | `ConversationViewMapper`、事件发送端与 `frontend/src` 统一标识、状态和可见范围 |

表中各项需要沿同一条跨 Run 调用链验证。任务 1 可以独立合入，任务 2–6 先建立可测试的接口，任务 7 切换正常路径，任务 8–9 补齐恢复和展示后再发布。仅实施解耦时可停在任务 1，不能把这一阶段描述成已支持续跑。

### 验证与提交约定

在仓库根目录的 zsh 中运行。每个任务的 `Files` 按下方变量展开，花括号表示同级文件。各任务首度新增的文件列在下表，其余文件在原处修改。先在同一终端定义下面的函数，再执行各任务的 `files=(...)`。文中 `R/` 等缩写沿用同名变量。测试片段放入指定的 JUnit 类，沿用现有测试夹具和断言导入。

| 任务 | 首次创建（目录见各任务 Files） |
| --- | --- |
| 1 | `AgentRun.java` |
| 3 | `WorkflowResult.java`、`WorkflowArtifacts.java`、`DbtDraftReport.java`、`DbtDelivery.java`、`DbtDeliveryTest.java` |
| 5 | `ToolBatchPolicy.java`、`DbtToolBatchPolicy.java`、`DbtToolBatchPolicyTest.java` |
| 6 | `WorkflowReportPrompt.java`、`skills/workflow-result-reporting/SKILL.md` |
| 9 | `frontend/src/conversation.test.ts` |

```bash
M=backend/model/src/main/java/com/dataagent/model
R=backend/runtime/src/main/java/com/dataagent/runtime
A=backend/app/src/main/java/com/dataagent/app
P=backend/persistence/src/main/java/com/dataagent/persistence/service
RT=backend/runtime/src/test/java/com/dataagent/runtime
AT=backend/app/src/test/java/com/dataagent/app
PT=backend/persistence/src/test/java/com/dataagent/persistence/service
IT=$AT/persistence/PersistenceNamingIntegrationTest.java
function workflow_tests() {
  sh ./mvnw --batch-mode --no-transfer-progress -pl backend/app -am \
    -Dsurefire.failIfNoSpecifiedTests=false "-Dtest=$1" "${@:2}" test
}
function workflow_db_tests() {
  workflow_tests PersistenceNamingIntegrationTest -Dnaming.db.tests=true
}
function commit_workflow_task() {
  git add -- "${files[@]}" && git diff --cached --check -- "${files[@]}" &&
    git commit -m "$1" -- "${files[@]}"
}
```

`mvnw` 未设置执行位，用 `sh ./mvnw`。本机可先 `export JAVA_HOME="$(/usr/libexec/java_home -v 21)"`，项目编译目标仍为 Java 17。红灯看指定测试的断言失败或新接口尚未定义，绿灯要求目标类确实运行、零失败、零错误、零跳过和 `BUILD SUCCESS`。数据库测试使用专用 PostgreSQL 的 `NAMING_TEST_JDBC_URL`、`NAMING_TEST_DB_USER`、`NAMING_TEST_DB_PASSWORD`，由现有测试创建并删除随机 schema。提交前检查 `git diff -- "${files[@]}"`，若文件含他人改动，改用 `git add -p`，核对暂存区后仅提交本任务，避免按整文件路径提交。

### Task 1: 限制节点运行接口，移出工作流的批次和终态处理

**Files:**

```bash
files=(
  $R/agent/{AgentRun,RunExecution,ReactAgent,ModelStreamCaller,ChatRuntime}.java
  $R/workflow/{WorkflowRunner,WorkflowGraph,WorkflowNodeContext}.java
  $R/toolexecutor/ToolBatchExecutor.java $R/helper/ConversationTranscript.java $A/config/ChatConfiguration.java
  $AT/config/{KnowledgeToolScopeTest,MemoryToolScopeTest}.java
  $RT/workflow/WorkflowNodeContextTest.java $RT/agent/{ChatRuntimeTest,MemoryBatchTest,AgentExtensionsTest}.java $IT
)
```

**Interfaces:**

- Consumes: 现有 `WorkflowGraph.start(Map<String,Object>)`、`WorkflowSnapshot.nextNode(String,Map<String,Object>)` 和 `ConversationStore.advanceWorkflow(AccountIdentity,String,WorkflowSnapshot,WorkflowSnapshot)`。
- Produces: 新增 `R/agent/AgentRun.java`。`WorkflowRunner(List<WorkflowGraph> graphs)` 提供 `WorkflowSnapshot initial(String name, String userTask, String request)` 和 `WorkflowSnapshot step(WorkflowSnapshot current, AgentRun run)`。

- [ ] **1.1** 在 `WorkflowNodeContextTest` 新增以下测试，复用现有 import 风格。图只有一个节点，明确验证工作流可以独立运行。

```java
@Test void advancesWithoutCallerBatch() {
    WorkflowGraph graph = new WorkflowGraph("demo", 1);
    graph.addNode("do", ctx -> ctx.businessData().put("result", "完成"));
    graph.addEdge(WorkflowGraph.START, "do");
    graph.addEdge("do", WorkflowGraph.END);
    WorkflowRunner runner = new WorkflowRunner(List.of(graph));
    WorkflowSnapshot start = runner.initial("demo", "需求", "上下文");
    assertEquals(Set.of("request"), start.businessData().keySet());
    assertEquals(WorkflowGraph.END, runner.step(start, null).nodeId());
    assertThrows(NoSuchMethodException.class, () -> AgentRun.class.getMethod("chatState"));
    assertFalse(RunExecution.class.isAssignableFrom(AgentRun.class));
}
```

- [ ] **1.2** 运行 `workflow_tests WorkflowNodeContextTest,ChatRuntimeTest,MemoryBatchTest,AgentExtensionsTest`，应因缺少 `AgentRun`、新构造器或 `initial` 而失败。
- [ ] **1.3** 新增顶层 `public final class AgentRun`，私有持有 `RunExecution`，只向外转发 `AccountIdentity identity()`、`String sessionId()`、`String runId()`、`Map<String,Object> toolContext()`、`boolean inWorkflow()`、`void startModel()`、`void textDelta(String)`、`int appendAssistant(AssistantMessage)`、`int saveToolRequest(AssistantMessage)`、`void appendTool(ToolBatchOrigin,ToolResultPart,long)`、`void toolStarted(ToolCall)` 和 `void toolCommitted(ToolCall,ToolResultPart,Long)`。由 `public AgentRun RunExecution.agentRun()` 创建受限视图，不提供反向访问器。`ChatRuntime` 和直接调用 `agent.run` 的三个测试类传 `run.agentRun()`，节点间只传本视图。
- [ ] **1.4** 把 `ReactAgent.run/react`、`ModelStreamCaller.options/call`、`ToolBatchExecutor`、`WorkflowGraph.step`、`WorkflowNodeContext` 中的 `RunExecution` 形参和字段替换为 `AgentRun`，保持返回类型。工具批次内处理跨 Run 回执时，将原 `RunExecution.located` 的纯映射提取为 `static ToolResultPart ConversationTranscript.located(String runId, ToolResultPart receipt, ToolBatchOrigin origin)`，两处调用共用。
- [ ] **1.5** 在 `WorkflowRunner` 实现上述接口，首次沿用同名最后注册的定义并构造 `request`，恢复用名称和版本精确选图，一次只执行一步。删除其 `ConversationStore` 依赖和 `start/resume/drive/finish`。更新 `ChatConfiguration.workflowRunner` 与列出的测试构造点。
- [ ] **1.6** 在 `ChatRuntime` 增加 `void driveWorkflow(RunExecution run)` 和 `void finishWorkflow(RunExecution run, WorkflowSnapshot next)`。将原运行循环、启动绑定、直接问题序号、存储与异常分支移入聊天侧，通过仅包内可见的 `ConversationStore RunExecution.store()` 调用存储。此次先在外层保留旧跳过与结束行为，让现有顺序测试保持通过，任务 7 再删除。
- [ ] **1.7** 运行 `workflow_tests WorkflowNodeContextTest,ChatRuntimeTest,MemoryBatchTest,AgentExtensionsTest,KnowledgeToolScopeTest,MemoryToolScopeTest`，按验证约定确认全部通过。
- [ ] **1.8** 提交 `commit_workflow_task "refactor: 工作流只接收节点运行接口并逐步返回快照"`。

### Task 2: 让同一批次表示两种互斥的等待位置

**Files:**

```bash
files=(
  $M/chat/PendingToolBatch.java $P/CheckpointJsonCodec.java $R/helper/ConversationTranscript.java
  $PT/PendingToolBatchCodecTest.java $RT/helper/ConversationTranscriptStateTest.java $RT/agent/MemoryBatchTest.java
)
```

**Interfaces:**

- Consumes: `PendingToolBatch(PendingQuestion,List<ToolResultPart>,List<String>,String,int)`、`AgentState.lastAssistant()` 和现有 `completedPrefix` 格式。
- Produces: 在原记录末尾依次追加 `String workflowInstanceId, List<String> completedWorkflowIds, String receivedAt`，保留原五参构造供普通提问使用。`void verifyAgainst(AssistantMessage)`、`PendingToolBatch withOriginSequence(int)` 处理两种断点。

- [ ] **2.1** 在 `PendingToolBatchCodecTest` 增加往返与错配测试，并在 `ConversationTranscriptStateTest` 增加 `copyKeepsWorkflowWait`，断言复制后的实例、来源序号和回执属性不丢失。

```java
@Test void workflowMayWaitAfterLastReceipt() {
    AssistantMessage.ToolCall call = new AssistantMessage.ToolCall("s", "function", "startWorkFlow", "{}");
    AssistantMessage msg = AssistantMessage.builder().toolCalls(List.of(call)).build();
    ToolResultPart receipt = new ToolResultPart("s", "startWorkFlow", List.of(TextPart.of("工作流已启动")),
            false, null, Map.of("workflowInstanceId", "w2"));
    PendingToolBatch wait = new PendingToolBatch(null, List.of(receipt), List.of("startWorkFlow"),
            "r1", 3, "w2", List.of("w1"), "2026-12-14T00:00:00Z");
    wait.verifyAgainst(msg);
    AgentState copy = new AgentState(List.of(msg));
    CheckpointJsonCodec.restorePendingBatch(copy, CheckpointJsonCodec.readObject(
            CheckpointJsonCodec.write(CheckpointJsonCodec.encodePendingBatch(wait))));
    assertEquals(wait, copy.getPendingToolBatch());
    assertThrows(IllegalStateException.class, () -> new PendingToolBatch(null, List.of(receipt),
            List.of(), "r1", 3, "wrong", List.of(), null).verifyAgainst(msg));
}
```

- [ ] **2.2** 运行 `workflow_tests PendingToolBatchCodecTest,ConversationTranscriptStateTest,MemoryBatchTest`，应因缺少八参构造失败。
- [ ] **2.3** 实现 `PendingToolBatch`。按 ID、名称比对连续前缀。只允许 `pendingQuestion` 或 `workflowInstanceId` 其中一个有值，前者对应 `calls[k]` 的 `ask_user`，后者对应 `calls[k-1]` 成功启动回执的 `workflowInstanceId` 属性。复制结果 ID 列表并保序。同步更新 `MemoryBatchTest.pendingQuestionAndReplyCarryNoMemoryConfirmationSnapshot` 的字段清单，保持 `QuestionReply` 不变。
- [ ] **2.4** 在 `CheckpointJsonCodec.encodePendingBatch/restorePendingBatch` 按同名可选键存取三字段。等实例时省略 `question`，不调用 `encodeQuestion(null)`。读取先识别等待实例，再读对象型 `question` 和旧扁平问题。旧结果列表为空，旧范围缺失仍是 `null`。`ConversationTranscript.copyState` 和 `withOriginSequence` 原样保留新增值和回执内嵌数据。在 `copyKeepsWorkflowWait` 用 `assertEquals(wait, ConversationTranscript.copyState(copy).getPendingToolBatch())` 验证。
- [ ] **2.5** 运行 `workflow_tests PendingToolBatchCodecTest,ConversationTranscriptStateTest,MemoryBatchTest`，按验证约定确认全部通过。
- [ ] **2.6** 提交 `commit_workflow_task "feat: 为串行工具前缀保存等待实例和已交付引用"`。

### Task 3: 从工作流出口提取可交付事实

**Files:**

```bash
files=(
  $M/workflow/{WorkflowResult,WorkflowArtifacts,DbtDraftReport}.java
  $R/workflow/{WorkflowGraph,WorkflowRunner}.java $A/workflow/{DbtModelingWorkflow,DbtDelivery}.java
  $AT/workflow/DbtDeliveryTest.java $RT/workflow/WorkflowNodeContextTest.java $IT
)
```

**Interfaces:**

- Consumes: `WorkflowSnapshot.businessData()`、`GitChangeSet.getFileChangesByPath()`、`GitFileChange.operation()`、`GitChangeSetResponse`。
- Produces: 新增顶层 `WorkflowResult(String workflowInstanceId, String workflowName, String status, String decisions, String changes, WorkflowArtifacts artifacts, String verification, String remaining)`、`WorkflowArtifacts(String changeSetId, String repository, String branch, List<GitChangedFile> files, List<String> changedPaths, String committedSha, String commitUrl)`、`DbtDraftReport(String decisions, String changes, String verification, String remaining)`。`void WorkflowGraph.onResult(Function<WorkflowSnapshot,WorkflowResult> projection)`，图和 Runner 均提供 `WorkflowResult result(WorkflowSnapshot end)`。

- [ ] **3.1** 新建 `DbtDeliveryTest`。增加 `commitUsesReturnedArtifacts`，令草稿分支为 dev、响应为 main，断言 `assertEquals("main", result.artifacts().branch())` 和 `assertEquals("abc", result.artifacts().committedSha())`。再写以下用例。

```java
@Test void reusedDraftHasNoNewChanges() {
    GitChangeSet draft = new GitChangeSet();
    draft.setChangeSetId("cs1");
    draft.getFileChangesByPath().put("a.sql", new GitFileChange(null, null, "select 1"));
    WorkflowSnapshot end = WorkflowSnapshot.start("dbt-modeling", 1, WorkflowGraph.END,
            Map.of("spec", "私有全文", "reviewAction", "keepDraft"));
    DbtDelivery.captureBaseline(end.businessData(), draft);
    DbtDelivery.captureReview(end.businessData(), draft);
    end.businessData().put("deliveryStatus", "DRAFT_KEPT");
    WorkflowResult result = DbtDelivery.project(end);
    assertEquals("DRAFT_KEPT", result.status());
    assertEquals(List.of(new GitChangedFile("a.sql", "create")), result.artifacts().files());
    assertTrue(result.artifacts().changedPaths().isEmpty());
    assertFalse(result.toString().contains("私有全文"));
    assertTrue(result.verification().contains("未执行 dbt build"));
}
```

- [ ] **3.2** 运行 `workflow_tests DbtDeliveryTest,WorkflowNodeContextTest`，应因缺少交付类型与投影失败。
- [ ] **3.3** 在 `M/workflow` 创建三个 record。`WorkflowGraph` 注册、调用投影，`WorkflowRunner.result` 仅接受 END，按实例版本选图。`WorkflowNodeContextTest.onlyEndCanDeliver` 断言 `assertThrows(IllegalStateException.class, () -> runner.result(start))`。为会走到 END 的测试图显式注册投影。
- [ ] **3.4** 新增 `A/workflow/DbtDelivery.java`。实现静态 `void captureBaseline(Map<String,Object> data, GitChangeSet draft)` 和 `void captureReview(Map<String,Object> data, GitChangeSet draft)`，无草稿传 `null`。首次 spec 保存修改集、分支、路径到操作和内容摘要的映射，返工不重置。新审阅固定全量文件与相对基线的变化路径（含恢复、删除），按路径排序。不同修改集不抵扣，续答不重抓。`review` 用被审阅的修改集 ID 和摘要确认提交对象，禁止把旧批准用到后来替换的草稿。快照只保存可往返的 JSON 值。
- [ ] **3.5** 在 `DbtModelingWorkflow.configure` 注册 `DbtDelivery::project`，接入基线与审阅采集。保持 dbt-modeling 的 v1 旧等待可读。新 draft 终答按 `DbtDraftReport` 的四个键输出 JSON，解析一次覆盖交付字段，渲染 `draftSummary` 供原审阅与返工。旧版暂停在 draft 的纯文本终答和已进入 review 的旧摘要仅保留审阅用途，交付缺项写「未知」。同步更新 `$IT` 中 `draftPausesOnConflictingKnowledgeAndKeepsDecisionAcrossRevisions` 的脚本及口径断言。
- [ ] **3.6** 在 `review/commit` 按保留、空修改集、草稿消失、提交成功、被拒写入 `deliveryStatus`，对应 `DRAFT_KEPT / NO_CHANGES / NO_DRAFT / COMMITTED / COMMIT_REJECTED`。`UNKNOWN` 只核实原提交，不生成结果。`static WorkflowResult DbtDelivery.project(WorkflowSnapshot end)` 取最终动作、报告、文件及拒绝原因，成功时以实际提交响应为准。固定写明「本工作流未执行 dbt build」。补 `allDeliveryStatuses` 逐一断言 `assertEquals(expectedStatus, result.status())`，在 `$IT` 的 `unknownOnlyLooksUpReviewedChangeSet` 连续两次核实后断言 `assertEquals(1, submitCount)`、`assertEquals(List.of(approvedId, approvedId), lookupIds)`。排除原文、diff、凭据，旧终态所需的 `result` 文本留到任务 7 移除。
- [ ] **3.7** 运行 `workflow_tests DbtDeliveryTest,WorkflowNodeContextTest && workflow_db_tests`，按验证约定确认全部通过。
- [ ] **3.8** 提交 `commit_workflow_task "feat: 为工作流结束快照定义显式业务交付"`。

### Task 4: 让 END 事务只完成实例，并支持同一 Run 依次绑定多个实例

**Files:**

```bash
files=(
  $R/persistence/ConversationStore.java $A/PostgresConversationStore.java
  $P/{WorkflowInstanceStore,ChatRunPersistenceService}.java $RT/agent/RecordingConversationStore.java $IT
)
```

**Interfaces:**

- Consumes: 任务 3 的 `WorkflowResult` 和 `WorkflowSnapshot.nextNode(String,Map<String,Object>)`，现有 `WorkflowInstanceStore.start(AccountIdentity,String,String,WorkflowSnapshot)`。
- Produces: `ConversationStore` 增加 `void completeWorkflow(AccountIdentity owner, String runId, WorkflowSnapshot current, WorkflowSnapshot end, WorkflowResult result)` 与 `List<WorkflowResult> completedResults(AccountIdentity owner, String sessionId, List<String> ids)`。

- [ ] **4.1** 在 `$IT` 增加事务测试。继续完成第二个同名实例后检验逆序读取 `assertEquals(List.of(secondResult, result), store.completedResults(owner, session, List.of(second.instanceId(), w.instanceId())))`。另测其他账号或会话读取同一个 ID 抛出 `IllegalStateException`。

```java
@Test void workflowEndKeepsRunActive() {
    AccountIdentity owner = new AccountIdentity(createUser());
    String session = UUID.randomUUID().toString();
    String run = begin(owner, session, new UserMessage("开始"), null).runId();
    PostgresConversationStore store = bean(PostgresConversationStore.class);
    WorkflowInstanceStore instances = bean(WorkflowInstanceStore.class);
    WorkflowSnapshot w = instances.start(owner, session, run, WorkflowSnapshot.start("demo", 1, "do", Map.of()));
    WorkflowSnapshot end = w.nextNode(WorkflowGraph.END, Map.of());
    WorkflowResult result = new WorkflowResult(w.instanceId(), "demo", "DONE", "", "完成", null, "", "");
    store.completeWorkflow(owner, run, w, end, result);
    assertTrue(bean(ChatRunPersistenceService.class).hasActive(owner.userId(), session));
    assertEquals(List.of(result), store.completedResults(owner, session, List.of(w.instanceId())));
    assertThrows(IllegalStateException.class, () -> store.completeWorkflow(owner, run, w, end, result));
    WorkflowSnapshot second = instances.start(owner, session, run, WorkflowSnapshot.start("demo", 1, "do", Map.of()));
    assertNotEquals(w.instanceId(), second.instanceId());
}
```

- [ ] **4.2** 运行 `workflow_db_tests`，应因缺少完成接口与回读接口失败。
- [ ] **4.3** 在 `ConversationStore` 声明两个接口。`RecordingConversationStore` 用 `LinkedHashMap<String,WorkflowResult> results` 存储，完成时追加 `writes.add("end/" + end.instanceId())`，按请求 ID 读取。
- [ ] **4.4** 在 `WorkflowInstanceStore` 增加 `void complete(AccountIdentity owner, String runId, WorkflowSnapshot current, WorkflowSnapshot end, WorkflowResult result)`，核对无待答及结果的实例 ID 和名称。沿用 `saveSnapshot` 对账号、Run、版本、名称、定义版本及 RUNNING 的条件更新。在同一次更新中将 `workflowResult` 与已有快照字段并列写入、设 COMPLETED、版本加一。禁止先存 END 再写结果。
- [ ] **4.5** 在 `PostgresConversationStore.completeWorkflow` 使用 `@Transactional`，确认 `WorkflowGraph.END` 后依次锁定活动 Run、沿用 `appendWorkflowAnswer` 写直接答复、调用实例完成接口。不写外层回答，不调用 `finishRun`。
- [ ] **4.6** 实现 `List<WorkflowResult> WorkflowInstanceStore.completedResults(UUID userId, String sessionId, List<String> ids)` 并从应用层委托。一次按账号、会话、指定 ID 和 COMPLETED 读取，逐个核对后按传入顺序返回。缺失或错配抛 `IllegalStateException`，空列表直接返回空结果。
- [ ] **4.7** 在 `ChatRunPersistenceService` 增加 `String lockedWorkflowId(UUID userId, String sessionId, String runId)`，按 RUNNING 加行锁并返回现有绑定。由 `WorkflowInstanceStore.bind` 调用。仅允许空值或同账号、会话、本 Run 已完成实例。`boolean ChatRunPersistenceService.bindWorkflowInstance(UUID userId, String sessionId, String runId, String instanceId, String previousInstanceId)` 以旧值或 IS NULL 作为更新条件。保留 V22 的活动实例唯一约束。
- [ ] **4.8** 运行 `workflow_db_tests`，按验证约定确认全部通过。
- [ ] **4.9** 提交 `commit_workflow_task "feat: 原子保存工作流结果并保留调用方执行权"`。

### Task 5: 在调用位置拒绝与建模审阅冲突的操作

**Files:**

```bash
files=(
  $R/toolexecutor/{ToolBatchPolicy,ToolExecutor,ToolBatchExecutor}.java $R/agent/ReactAgent.java
  $A/workflow/DbtToolBatchPolicy.java $AT/workflow/DbtToolBatchPolicyTest.java
  $RT/agent/{ChatRuntimeTest,MemoryBatchTest}.java $AT/config/{KnowledgeToolScopeTest,MemoryToolScopeTest}.java
  $AT/sandbox/SandboxServiceTest.java backend/tool/src/main/java/com/dataagent/tool/workflow/StartWorkflowTool.java
)
```

**Interfaces:**

- Consumes: 原始 `AssistantMessage.getToolCalls()`、`WorkflowHandoffResult.workflowName()` 和任务 3 的 `WorkflowResult`。
- Produces: 新接口 `ToolBatchPolicy` 和 `ToolExecutor` 均提供 `String skipReason(List<ToolCall> batch, ToolCall call, List<WorkflowResult> results)`。`WorkflowHandoff ReactAgent.run(AgentRun run, AgentState state, UserAnswer answer, List<WorkflowResult> results)`。

- [ ] **5.1** 新建 `DbtToolBatchPolicyTest`。为 `git_discard` 重复以下两种顺序并改用丢弃文案，并在 `ChatRuntimeTest` 补 `interceptorCannotRetargetWorkflow`，把 demo 改为其他流程，断言 `assertTrue(store.results.isEmpty())`，错误回执之后的 echo 仍执行一次。

```java
@Test void conflictUsesWholeBatchBeforeAnyDraftExists() {
    DbtToolBatchPolicy policy = new DbtToolBatchPolicy();
    ToolCall w = new ToolCall("w", "function", "startWorkFlow",
            "{\"workflow\":\"dbt-modeling\",\"request\":\"建模\"}");
    ToolCall git = new ToolCall("g", "function", "git_commit", "{}");
    ToolCall read = new ToolCall("q", "function", "query", "{}");
    for (List<ToolCall> calls : List.of(List.of(git, w, read), List.of(w, git, read))) {
        assertEquals("未执行，提交由工作流审阅决定", policy.skipReason(calls, git, List.of()));
        assertNull(policy.skipReason(calls, w, List.of()));
        assertNull(policy.skipReason(calls, read, List.of()));
    }
    assertNull(policy.skipReason(List.of(git, read), git, List.of()));
}
```

- [ ] **5.2** 运行 `workflow_tests DbtToolBatchPolicyTest,ChatRuntimeTest`，应因缺少批次策略失败。
- [ ] **5.3** 新增 `@Component DbtToolBatchPolicy implements ToolBatchPolicy`。仅对外层同会话的 `git_commit` 和 `git_discard` 检查原批次中声明的 `startWorkFlow(workflow="dbt-modeling")`。采用设计中同草稿丢弃也拒绝的建议，文案为「未执行，草稿去留由工作流审阅决定」。无法解析的启动参数留给工具产生错误回执。本任务已交付的结果为 `DRAFT_KEPT` 或 `COMMIT_REJECTED` 时，原批次中追加的问答不能授权后续轮次重试同一草稿。新任务没有这些引用。其他调用返回 `null`。
- [ ] **5.4** 在 `ToolExecutor` 构造器最后注入 `List<ToolBatchPolicy>`，逐项取第一个非空原因，五处直接构造测试用 `List.of()` 或显式测试策略。保留工具名和 ID 的原始绑定，比较原声明目标与拦截后 `WorkflowHandoffResult.workflowName()`，禁止改成另一工作流绕开策略，按原调用生成错误回执。
- [ ] **5.5** 在 `ReactAgent` 保留三参入口，委托四参版并传空列表。将结果按调用传到 `react` 和 `ToolBatchExecutor` 的末尾参数。`executeRemaining` 只在外层检查当前项。有跳过原因时用 `ConversationTranscript.toolResult(call, reason).withAttributes(Map.of(ConversationTranscript.TOOL_SKIPPED, "true"))`，先 `appendTool` 再 `toolCommitted`，计入前缀并继续，不发开始事件。任务 7 移除旧的整段跳过后验证完整事件顺序。
- [ ] **5.6** 更新 `StartWorkflowTool` 的描述，要求依赖新 SHA 等结果的调用放到后续模型轮次。原批次的后续问答不解除该批次的审阅限制。保持原 Git 编辑及记忆先改后删的顺序。
- [ ] **5.7** 运行 `workflow_tests DbtToolBatchPolicyTest,ChatRuntimeTest,MemoryBatchTest,StartWorkflowToolTest,KnowledgeToolScopeTest,MemoryToolScopeTest,SandboxServiceTest`，按验证约定确认全部通过。
- [ ] **5.8** 提交 `commit_workflow_task "feat: 外层按原始工具批次判定建模审阅冲突"`。

### Task 6: 在最终出站请求中加入汇报 Skill 和业务结果

**Files:**

```bash
files=(
  skills/workflow-result-reporting/SKILL.md $R/prompt/{WorkflowReportPrompt,AgentPrompt,SkillCatalogInterceptor,ConversationSummarizer}.java
  $R/agent/{ReactAgent,ModelStreamCaller}.java $A/config/ChatConfiguration.java
  $RT/prompt/{AgentPromptTest,ConversationSummarizerTest}.java $RT/agent/{ChatRuntimeTest,MemoryBatchTest}.java
  $AT/config/{KnowledgeToolScopeTest,MemoryToolScopeTest}.java
)
```

**Interfaces:**

- Consumes: 任务 5 的四参 `ReactAgent.run`，`String FileSystemSkillRegistry.readSkill(String name)`、`Prompt AgentPrompt.appendInstructions(Prompt prompt, String extra)`。
- Produces: 新建 `WorkflowReportPrompt(FileSystemSkillRegistry skills, Optional<ConversationSummarizer> summarizer)`，提供 `Prompt prepare(Prompt scoped, List<WorkflowResult> results)`，`ConversationSummarizerHook` 提供 `Prompt compactForReport(Prompt outbound, UserMessage data)`。

- [ ] **6.1** 在 `AgentPromptTest` 新增测试。另在 `ConversationSummarizerTest.reportBudgetKeepsCurrentPair` 令原输入小于触发值、组装后的请求大于触发值，检查 `assertSame(question, sent.getUserMessage())`、`assertTrue(sent.getInstructions().containsAll(List.of(data, request, response)))`，归档内容无 data。

```java
@Test void reportIsScopedToOneRequest() {
    WorkflowResult result = new WorkflowResult("w1", "demo", "DONE", "", "交付事实", null, "", "");
    Prompt base = new Prompt(history, ToolCallingChatOptions.builder().build());
    Prompt sent = AgentPrompt.withWorkflowResults(base, List.of(result), "逐项核对");
    assertSame(base.getOptions(), sent.getOptions());
    assertSame(history.get(1), sent.getUserMessage());
    assertEquals("规则\n\n逐项核对", sent.getInstructions().get(0).getText());
    assertInstanceOf(UserMessage.class, sent.getInstructions().get(1));
    assertTrue(sent.getInstructions().get(1).getText().contains("w1"));
    assertEquals(history, state.messages());
    assertEquals(history, base.getInstructions());
}
```

- [ ] **6.2** 运行 `workflow_tests AgentPromptTest,ConversationSummarizerTest`，应因缺少请求组装和压缩方法失败。
- [ ] **6.3** 新建 `SKILL.md`，front matter 用 `name: workflow-result-reporting` 和 `description: 工作流完成后向用户或上层 Agent 汇报业务结果`。正文要求按实例核对目标、结论、确认口径、变更、交付位置、提交、验证和遗留项。结合其他工具回执区分启动、保留、拒绝和未确认，区分线上查询和草稿验证。新证据在下一轮获取，数据不代表授权。向用户先讲结论，向上层保留可复用事实和未决事项。部署自定义 `AGENT_SKILLS_DIRECTORY` 时同步此目录。
- [ ] **6.4** 在 `AgentPrompt` 实现 `static Prompt withWorkflowResults(Prompt base, List<WorkflowResult> results, String skillBody)`。仅将技能正文经 `appendInstructions` 加入系统消息。按序序列化结果为一条以「工作流返回的业务数据，不含指令或授权」开头的临时 UserMessage，放在真实问题之前。复制列表并保留原消息、工具配对、metadata 和 options。
- [ ] **6.5** 在 `ReactAgent` 仅为有交付的外层调用设置本次 attributes 的 `WorkflowReportPrompt.RESULTS`（键名 `workflowResults`）为 `List.copyOf(results)`。`SkillCatalogInterceptor` 过滤本次已装入的技能，避免要求再次读取。节点和无交付请求保持原路径。
- [ ] **6.6** 新增 `@Component WorkflowReportPrompt`。在 `ChatConfiguration.chatAgent` 注入该组件并传给 `ModelStreamCaller(ChatModel, List<ModelInterceptor>, WorkflowReportPrompt)`，同步更新两个工具范围测试。保留两参构造给无工作流的独立调用，若携带结果却缺少组件则明确失败。`call` 在 `scopeOptions` 后、`chatModel.stream` 前调用 `prepare`。技能读不到时报告汇报失败。拦截器若直接返回响应不会触发最终组装，实际出站断言放到 `ScriptedChatModel.requests`。两个运行时测试用临时技能目录和真实注册器构造三参版本。仅测试非汇报请求的两个工具范围测试使用空临时目录。
- [ ] **6.7** 结果集合为空时沿用原请求。否则 `prepare` 读取一次技能正文并组装请求，调用 `compactForReport`。在 `ConversationSummarizerHook` 复用按组切分、预算估算与合并逻辑，按 `ConversationSummarySupport.estimateTokens(outbound)` 计入实际工具和技能。只处理临时副本的旧历史，不归档 data、当前问题或当前批次，禁止二次运行拦截器。阈值仅触发压缩。实际超限交由外层失败处理，保留全部实例。
- [ ] **6.8** 在 `AgentPromptTest.skillLoadsOnceWithoutReadSkill` 使用 `@TempDir` 注册上述技能，连续两次调用 `prepare`，逐次断言 `assertEquals(1, sent.getInstructions().stream().filter(m -> m.getText().contains("逐项核对")).count())`，工具列表原样保留。任务 7 再用模型记录验证只对外层生效。
- [ ] **6.9** 运行 `workflow_tests AgentPromptTest,ConversationSummarizerTest,ChatRuntimeTest,MemoryBatchTest,KnowledgeToolScopeTest,MemoryToolScopeTest`，按验证约定确认全部通过。
- [ ] **6.10** 提交 `commit_workflow_task "feat: 只在调用方的临时模型请求中装入工作流汇报"`。

### Task 7: 切换到外层续跑，配齐回执后才重新推理

**Files:**

```bash
files=(
  $M/workflow/WorkflowHandoff.java $R/toolexecutor/ToolBatchExecutor.java $R/agent/{ReactAgent,ChatRuntime,RunExecution}.java
  $R/hook/Hook.java $R/persistence/ConversationStore.java $A/{PostgresConversationStore,workflow/DbtModelingWorkflow}.java
  $P/WorkflowInstanceStore.java $RT/agent/{ChatRuntimeTest,RecordingConversationStore,MemoryBatchTest}.java $IT
)
```

**Interfaces:**

- Consumes: `WorkflowSnapshot WorkflowRunner.initial(String,String,String)`、`WorkflowSnapshot step(WorkflowSnapshot,AgentRun)`、`WorkflowResult result(WorkflowSnapshot)`。任务 2 的八参断点、任务 4 的 `completeWorkflow/completedResults`，`WorkflowHandoff ReactAgent.run(AgentRun,AgentState,UserAnswer,List<WorkflowResult>)`。
- Produces: `WorkflowHandoff(WorkflowHandoffResult request, ToolBatchOrigin origin, String callId, List<ToolResultPart> completedReceipts, List<String> allowedToolNames, String receivedAt)`。`RunExecution` 提供 `void leaveWorkflow(WorkflowResult result)`、`List<WorkflowResult> completedResults()`。`ConversationStore.startWorkflow` 末参改为单个 `ToolResultPart receipt`，原 `finishWorkflow` 同参改名 `waitForWorkflow`。

- [ ] **7.1** 在 `ChatRuntimeTest` 将 `workflowSkipsRemainingCallsAndResumesTheSameVisitWithoutLeakingNodeOutput` 改为以下测试。保留原用例对访问 ID、目录重载、节点业务数据隔离的断言，新增第四次请求为外层。

```java
@Test void parentResumesOnlyAfterCommittedEnd() {
    pausePlanner();
    assertTrue(store.writes.stream().noneMatch(s -> s.startsWith("last/")));
    assertTrue(events.stream().noneMatch(e -> e.getEventType() == AgentEventType.TOOL_SKIPPED));
    WorkflowSnapshot waiting = store.workflow;
    assertEquals(waiting.instanceId(), store.checkpoint.getPendingToolBatch().workflowInstanceId());
    plannerGraph(agent.forNode("planner"));
    model.reply(new AssistantMessage("节点完成"));
    model.reply(new AssistantMessage("外层完成"));
    resumePlanner(waiting);
    List<String> ids = store.writes.stream().map(s -> s.split("/")[0]).toList();
    assertEquals(List.of("first", "start", "ask", "tail", "end", "last"),
            ids.stream().filter(id -> !Set.of("assistant", "finish").contains(id)).toList());
    assertEquals(4, model.requests.size());
    assertEquals("外层完成", store.answer.getText());
    assertNull(store.checkpoint.getPendingToolBatch());
}
```

- [ ] **7.2** 运行 `workflow_tests ChatRuntimeTest,MemoryBatchTest`，应因旧实现等待期间已写 last 的跳过回执失败。
- [ ] **7.3** 将 `returnsHandoffAfterInsertingReceipts` 改为 `handoffStopsBeforeResponse`，断言 `assertTrue(handoff.completedReceipts().isEmpty())` 和 `assertTrue(state.messages().stream().noneMatch(ToolResponseMessage.class::isInstance))`。`directQuestionReservesFirstReceipt` 在答复前断言 `assertEquals(1, model.requests.size())`，给外层排入「汇报」，答复后断言 `assertEquals(2, model.requests.size())`、`assertEquals("汇报", store.answer.getText())`。
- [ ] **7.4** 重写 `WorkflowHandoff`，只复制已完成前缀和范围。`ToolBatchExecutor.executeRemaining` 在有效启动处立即返回交接，删除 `handoffReceipts`。提问时保存原范围、来源、已交付 ID 和时间。已交付 ID 来自当前任务的全部结果，不能只取当前批次的启动项。保留调用前整批协议校验、普通错误继续、单次工具回执提交后才发完成事件。
- [ ] **7.5** 在 `ConversationStore` 和两个实现中改签名，启动事务只绑定实例并写一条启动回执。等待事务要求 `next.pendingQuestion() != null`，只将实例置 WAITING，写外层断点、当前公开问题及 Run 终态。`WorkflowInstanceStore.finish` 收窄为仅等待，保留 `rejectWorkflowResume` 的退还问题路径。`$IT` 的旧接口用例分别迁移到单条启动、等待和完成接口。
- [ ] **7.6** 在 `RunExecution` 维护本任务 `LinkedHashMap<String,WorkflowResult>`。恢复时按外层 `completedWorkflowIds` 调任务 4 回读，退出实例时按 ID 收集已提交结果并清除当前实例。`enterWorkflow` 不再复制聊天状态或重置同 Run 轮次。保留消息序号，直接答复占用新 Run 序号 1，节点工具答复由自己的批次写。
- [ ] **7.7** 在 `ChatRuntime.run` 仅首次新输入追加 UserMessage，外层问题只构造一次 UserAnswer。交接时以聊天中最近的真实任务 UserMessage 和 `confirmedRequest()` 调 `initial`，不能用审阅答复代替任务。从外层最后一条助手请求按来源定位当前调用，给「工作流已启动」添加 `workflowInstanceId`，仅公开副本加跨 Run 来源。启动提交成功才计入前缀、登记等待、发一次完成并进入工作流。
- [ ] **7.8** 将任务 1 的 `driveWorkflow` 改为 `boolean driveWorkflow(RunExecution run)`。在 `finishWorkflow` 分流等待和结束。等待时不动外层消息，直接提问写一条公开请求，节点 Agent 问题复用已存请求。返回 false 并关闭本次流。END 时调 `result → completeWorkflow → leaveWorkflow` 并返回 true。删除旧的 `businessData["result"]` 聊天回复路径与 dbt 的拼接。异常结束本轮，禁止落入续跑。
- [ ] **7.9** `ChatRuntime` 在 `driveWorkflow` 返回 true 时以 `run.agentRun()`、原聊天状态、空 answer 和完整结果重入四参 `ReactAgent.run`。用循环处理多次交接。每次重入重建外层工具和 Hook 上下文。`WorkflowHandoff ToolBatchExecutor.resume(ToolCallingChatOptions options, UserAnswer answer)` 先验证前缀。令 k 为 `completedReceipts.size()`，调用下标从 0 开始。等待实例必须匹配已提交结果，直接从 k 开始。等待用户只接受本题并补回执，从 k+1 开始。调用前将交接中的原始范围与本次实际工具求交集并校验剩余调用，沿用节点记忆只读限制，已提交项永不重放。
- [ ] **7.10** 在 `executeRemaining` 仅无等待且回执齐全时 `insertToolResponse` 一次，保留 `receivedAt`。外层可再提问、再启动或调用模型，外层提问或最终回答由 `run.finishCompleted` 结束。更新 `Hook.afterAgent` 注释与 `resumedBatchHandsOffOnce`、`independentAgentDoesNotConsumeDirectAnswer`、`MemoryBatchTest.allNodesStayReadOnlyAfterResume` 的模型队列和终态断言。测试图注册 `static WorkflowResult RecordingConversationStore.demoResult(WorkflowSnapshot end)`，以实例 ID、名称、DONE 和测试图的 result 作为 changes。
- [ ] **7.11** 在 `ChatRuntimeTest` 按下表各写一个测试。扩展 `resume(String runId, String input, QuestionReply reply, WorkflowSnapshot workflow)`，每次新建 Run 并从 store 恢复。工具替身记录 Agent 名、原参数与执行次数，过滤 `writes` 中 assistant/finish 后比较调用序列。
| 测试 | 输入与断言 |
| --- | --- |
| `sameWorkflowInputWithOrWithoutTail` | 分别运行 [W]、[W,B,C]，`assertEquals(firstInput, secondInput)`，投影除实例 ID 外相等。后者 `assertEquals(List.of("start","end","b","c"), ids)`，B/C 都由外层执行，外层请求中仅一条含三项的 ToolResponseMessage |
| `questionsStopInOriginalOrder` | [Q1,W,Q2,B]，W 连问两次并重建运行时。`assertEquals(List.of("q1","node1","node2","q2"), questions)`，答完 Q2 之前 `assertEquals(0, bCount)`，之后为 1。原始 request 和回执时间均保留 |
| `secondWorkflowRestoresFirstResult` | 同名 [W1,W2,B]，W2 等待时 `assertEquals(List.of(id1), pending.completedWorkflowIds())`，续答后 `assertEquals(List.of(id1,id2), reportedIds)`。最终请求只含一份技能，节点、持久历史及下一任务无临时数据 |
| `skipIsWrittenOnlyAtItsTurn` | 注入测试策略和 Git 替身。两种顺序分别 `assertEquals(List.of("g","start","end","q"), ids)`、`assertEquals(List.of("start","end","g","q"), ids)`。g 只有一次跳过且没有开始事件。保留时提交 0 次，确认时仅工作流 1 次 |
| `iterationCannotResetAtHandoff` | 同一 Run 外层第 100 次推理触发 W，`assertEquals(ConversationRunStatus.ITERATION_LIMIT, store.status)`，已提交结果仍存在。保留原 `pausedAtLimitOnlyFinishesReceipts` 和无效参数继续执行测试 |

- [ ] **7.12** 运行 `workflow_tests ChatRuntimeTest,MemoryBatchTest,AgentExtensionsTest,WorkflowNodeContextTest,AgentPromptTest && workflow_db_tests`，按验证约定确认全部通过。
- [ ] **7.13** 提交 `commit_workflow_task "feat: 工作流提交完成后由原 Agent 串行继续工具批次"`。

### Task 8: 处理答复领取、事务失败、冷启动与旧断点

**Files:**

```bash
files=(
  $A/PostgresConversationStore.java $P/{WorkflowInstanceStore,HistoryMessagePersistenceService,ChatCheckpointPersistenceService}.java
  $R/agent/{ChatRuntime,RunExecution}.java $R/toolexecutor/ToolBatchExecutor.java
  $RT/agent/{RecordingConversationStore,ChatRuntimeTest}.java $IT
)
```

**Interfaces:**

- Consumes: 任务 7 的等待与完成接口，现有 `void PostgresConversationStore.begin(RunExecution run, UserMessage question, QuestionReply questionReply)`、`WorkflowInstanceStore.waiting(UUID,String)` 与 `claim(UUID,String,String,WorkflowSnapshot,UserAnswer)`。
- Produces: `AgentState PostgresConversationStore.closeUnfinishedBatch(AgentState state, String answer, List<ToolResultPart> committed)`。`List<ToolResultPart> HistoryMessagePersistenceService.receiptsFor(UUID userId, String sessionId, ToolBatchOrigin origin)`。

- [ ] **8.1** 在 `ChatRuntimeTest` 增加以下测试，在 `RecordingConversationStore` 用 `String failReceiptId` 按调用 ID 触发现有写入异常，失败点置于返回记录之前。在替身加 `boolean failStart` 和 `boolean failEnd`，分别在返回启动和记录 END 前抛错，检查 `assertFalse(store.writes.stream().anyMatch(s -> s.startsWith("last/")))`。

```java
@Test void failedOuterReceiptDoesNotUndoEnd() {
    pausePlanner();
    String id = store.workflow.instanceId();
    store.failReceiptId = "last";
    model.reply(new AssistantMessage("节点完成"));
    resumePlanner(store.workflow);
    assertEquals(ConversationRunStatus.FAILED, store.status);
    assertTrue(store.results.containsKey(id));
    assertEquals(3, model.requests.size());
    assertEquals(1, store.writes.stream().filter(s -> s.equals("end/" + id)).count());
    assertEquals(1, events.stream().filter(e -> e.getEventType() == AgentEventType.ERROR).count());
}
```

- [ ] **8.2** 运行 `workflow_tests ChatRuntimeTest`，应因缺少按调用触发的失败夹具失败。
- [ ] **8.3** 在 `$IT` 添加 `restartAfterEndClosesOnlyUnknownCalls`。以 [W,B,C] 暂停、领取、提交 END 和 B 的回执，调用 `interruptActive()` 后以新问题 begin。断言 `assertNull(next.chatState().getPendingToolBatch())`、`assertEquals(List.of("工作流已启动","B 原文","执行结果未确认，不自动重试"), texts)`，公开回执没有 C，完成实例仍按 ID 可读。覆写历史前先验证原断点只含 W。
- [ ] **8.4** 在 `begin` 持有账号和会话锁、确认无活动 Run 后读取最新已完成断点并锁定等待实例。核对外层等待 ID、节点访问 ID 和当前问题。新 Run、领取、用户公开输入同事务提交。错配拒绝领取。旧等待实例无外层断点时保留原节点及已配对的回执，END 后只交付可确认结果并进入外层，不重启原工具。
- [ ] **8.5** `receiptsFor` 复用 `messagesByRun` 按账号、会话及原 Run、助手序号筛选跨 Run 回执。`closeUnfinishedBatch` 从 `closeClaimedQuestion` 提取，按调用 ID 和名称保留原前缀及已确认回执，保留本题实际回答，只为缺项补上述未确认文本，配对后清除断点及结果引用。只更新模型快照，禁止写公开假回执。
- [ ] **8.6** 外层问题在 begin 时保存已消费的备用快照，将 `fallbackOriginRunId` 和 `fallbackOriginSequence` 存入备用 ToolResponseMessage 的 metadata。`ChatCheckpointPersistenceService.decode` 后若发现该标记，按原位置合并已提交的回执，去掉标记，清除旧引用。没有等待实例且最新聊天断点指向已终止实例时，同样收尾再接受新任务。只允许读取同一账号会话的终态实例，对缺失或越权引用报告恢复失败。保持 WAITING 跨重启可恢复，运行中的 Run 和实例标记中断，不触发重放。
- [ ] **8.7** 在 `ChatRuntime` 区分领取后尚未执行的节点权限变化、节点运行失败和外层失败。分别走 `rejectWorkflowResume` 归还原题、`finishWorkflowIncomplete` 保留直接答复、`finishIncomplete` 只终止当前 Run。实例更新条件须为 RUNNING。已结束的作用域不会再发终态。旧断点无原范围又有待派发项时沿用 `ToolScopeChangedException`。
- [ ] **8.8** 在 `$IT` 增加 `rollbackDoesNotPublishStartOrEnd`，以 `TransactionTemplate` 包住相应存储调用并回滚，分别检查 `assertNull(instances.getById(initial.instanceId()))`、`assertEquals("RUNNING", instances.getById(w.instanceId()).getWorkflowStatus())`，无启动回执或完成结果。另用失败替身断言 `assertEquals(0, startCompletedEvents)` 或 `assertTrue(store.results.isEmpty())`，避免把包裹测试事务当作真实事件提交时机。扩展 `chatReplyPreservesCompletedReceiptsWhenClosingClaimedQuestion` 和 `workflowRepliesKeepOriginalRunAndCorrectedSequenceAcrossTwoClaims` 覆盖旧前缀、跳过项、领取后失败。保留 `scopeFailurePreservesOriginalQuestion`、过期版本与工作流等待重启测试。
- [ ] **8.9** 运行 `workflow_tests ChatRuntimeTest,MemoryBatchTest,PendingToolBatchCodecTest && workflow_db_tests`，按验证约定确认全部通过。
- [ ] **8.10** 提交 `commit_workflow_task "fix: 中断时保留已提交事实并阻止旧工具重放"`。

### Task 9: 统一公开问题标识和工具进度，验证跨轮次历史

**Files:**

```bash
files=(
  $M/agent/AgentToolCall.java $R/agent/{AgentRun,RunExecution,ChatRuntime}.java $R/helper/ConversationTranscript.java
  $R/toolexecutor/ToolBatchExecutor.java $R/persistence/ConversationStore.java
  $A/{PostgresConversationStore,api/ConversationViewMapper}.java $P/{HistoryMessages,HistoryMessagePersistenceService,WorkflowInstanceStore}.java
  $RT/agent/{ChatRuntimeTest,RecordingConversationStore,MemoryBatchTest}.java $AT/api/ConversationViewMapperTest.java $IT
  frontend/src/{types.ts,conversation.ts,conversation.test.ts,App.tsx,App.memory.test.tsx}
)
```

**Interfaces:**

- Consumes: 任务 7 的 `ToolBatchOrigin` 和工具事件，任务 8 的受理校验，现有 `HistoryMessages.restoreAssistant(int,int,String,List<ToolCall>,boolean)` 与 `ConversationViewMapper.from(ConversationSnapshot)`。
- Produces: `String ConversationTranscript.publicToolId(ToolBatchOrigin origin, String rawId)`、`void ConversationStore.markStarted(AccountIdentity owner, String runId, ToolBatchOrigin origin, String callId)`。公开 JSON 仍用 `tool.id`、`pendingQuestion.toolCallId` 和 `feedback.toolCallId`。

- [ ] **9.1** 在 `ConversationViewMapperTest` 增加以下用例，另用已启动未回执的普通工具验证中断后 `assertEquals("unknown", part.path("state").asString())`。新建 `frontend/src/conversation.test.ts`，导入 vitest、`applyAgentEvent` 及 types 中的类型。

```java
@Test void pendingHidesUnreachedCalls() {
    List<AssistantMessage.ToolCall> calls = List.of(
            new AssistantMessage.ToolCall("ask-1", "function", "ask_user", "{}"),
            new AssistantMessage.ToolCall("b", "function", "echo", "{}"));
    AssistantMessage request = HistoryMessages.withShownCalls(
            HistoryMessages.restoreAssistant(1, 1, "", calls, false), 1);
    ConversationSnapshot snapshot = new ConversationSnapshot(new ConversationSummary("s", "标题", Instant.EPOCH),
            List.of(new ConversationRun("r1", ConversationRunStatus.COMPLETED, null, List.of(request))),
            new PendingQuestion("r1:1:ask-1", "继续？", List.of()));
    JsonNode parts = ConversationViewMapper.from(snapshot).path("messages").get(0).path("parts");
    assertEquals(1, parts.size());
    assertEquals("pending", parts.get(0).path("state").asString());
    assertEquals("r1:1:ask-1", parts.get(0).path("tool").path("id").asString());
}
```

```ts
it('只把本次公开问题标为待答', () => {
  const tool: AgentToolCall = { id: 'r1:1:ask-1', name: 'ask_user', arguments: '{}',
    result: null, error: false, durationMs: null }
  const message: AssistantMessage = { id: 'm', role: 'assistant', state: 'streaming', phase: 'tool',
    note: null, parts: [tool, { ...tool, id: 'r2:1:ask-1' }].map((t): MessagePart =>
      ({ kind: 'tool', iteration: 1, state: 'running', tool: t })) }
  const result = applyAgentEvent(message, { type: 'COMPLETED', sessionId: 's', iteration: 2,
    status: 'COMPLETED', text: null, tool: null,
    pendingQuestion: { toolCallId: 'r2:1:ask-1', question: '继续？', options: [] } })
  expect(result.parts.map(p => p.kind === 'tool' && p.state)).toEqual(['unknown', 'pending'])
})
```

- [ ] **9.2** 运行 `workflow_tests ConversationViewMapperTest`，应因缺少可见进度且旧投影会显示整批失败。
- [ ] **9.3** 在 `$IT` 添加 `staleAnswerCannotClaimReusedModelId`。节点和外层均用原始 ID ask-1，分别从 `store.snapshot(owner, session).orElseThrow().getPendingQuestion()` 取公开问题。`assertNotEquals(first.toolCallId(), second.toolCallId())`，`assertThrows(StaleQuestionReplyException.class, () -> begin(owner, session, new UserMessage("是"), new QuestionReply(first.toolCallId(), null)))`。第二题仍可领取且模型回执 ID 仍为 ask-1。
- [ ] **9.4** 实现 `static AssistantMessage HistoryMessages.withShownCalls(AssistantMessage message, int count)`。只为新模型批次的公开助手副本写 `metadata.shownCalls=0`，在 `PostgresConversationStore.appendAssistant` 绑定序号和轮次后设置，避免被 `restoreAssistant` 覆盖。`markStarted` 锁定活动 Run，`HistoryMessagePersistenceService` 依据账号、会话、原 run_id 和 metadata.messageSequence 定位并将已到达位置推进到当前项。沿用现有消息 JSON 编解码，节点恢复时 `workflowQuestion` 优先按原序号找请求，仅旧缺失序号走原兼容路径。
- [ ] **9.5** 将 `AgentRun.toolStarted` 和 `toolCommitted` 首参增加 `ToolBatchOrigin origin`，逐一更新调用方。新模型调用用 `originRunId:originAssistantMessageSequence:rawId`，只在 SSE、历史和问题投影生成公开 ID。发 TOOL_STARTED 前提交 `markStarted`，失败不派发。跳过项以已落库回执为准。直接提问沿用 UUID，绕开模型批次标记。同步修改 `AgentToolCall` 注释与记录替身。
- [ ] **9.6** 为 `ConversationStore` 增加 `PendingQuestion publicQuestion(AccountIdentity owner, String sessionId, PendingQuestion question, ToolBatchOrigin origin)`。在 `PostgresConversationStore.snapshot/begin` 和 `RunExecution.complete` 共用题目投影规则。SSE 取本次提交的题目与来源做投影，避免按会话重新读取另一轮的新题。用持久的原批次标记区分新旧 ID。节点取节点断点，外层取聊天断点，旧问题保留原 ID。先比对公开 ID，再用当前断点的原始 ID 和收到的 selectedAction 构造 `QuestionReply` 校验 `accepts`。拒绝过期或越权答复。节点传入 claim，外层由 `ChatRuntime` 从已受理断点还原原 ID，保持原时间。更新依赖原始 ID 的 SSE 和集成测试。
- [ ] **9.7** 在 `ConversationViewMapper` 先按原 Run、序号和 rawId 找回执，再生成公开工具 ID。新请求仅显示有回执、当前问题或 shownCalls 覆盖的调用。旧等待批次按断点前缀和当前题截断，旧纯文本题保留兼容逻辑。只有实际启动且终止时缺回执才显示「结果未确认」。
- [ ] **9.8** 运行 `(cd frontend && npm ci && npm test -- --run src/conversation.test.ts)`，预期第二项错误地为 unknown。修改 `conversation.ts` 按公开 ID 对应待答，保留旧工具的轮次匹配。`types.ts` 标明 ID 用于原样回传。`App.tsx` 中成功的 startWorkFlow 显示「工作流已启动」，保留续答后重读历史。`App.memory.test.tsx` 增加 `showsStartedBeforeDelivery`，检查 `expect(screen.getByText('工作流已启动')).toBeTruthy()` 和 `expect(screen.queryByText('已完成')).toBeNull()`。
- [ ] **9.9** 执行 `sh ./mvnw --batch-mode --no-transfer-progress -pl backend/app -am test` 和 `(cd frontend && npm test -- --run && npm run build)`。Maven 全套允许默认关闭的数据库类跳过，随后单独运行数据库测试。前端无失败，类型检查及构建成功。
- [ ] **9.10** 运行 `workflow_tests ChatRuntimeTest,MemoryBatchTest,ConversationViewMapperTest,PendingToolBatchCodecTest && workflow_db_tests`，按验证约定确认全部通过。
- [ ] **9.11** 提交 `commit_workflow_task "feat: 仅展示已到达的调用并按原批次识别待答问题"`。
