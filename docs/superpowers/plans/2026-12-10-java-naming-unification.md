# Java 命名统一 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 落实命名审查中的全面统一方案，使类型和变量直接表达业务用途，同时保持现有行为、公开协议和已存数据可读性。

**Architecture:** 保留现有五模块、包结构和职责划分，按存储边界、快照、运行时、Git、实体映射、其他工具及 API 七个任务顺序推进。一个公共符号的定义和全部消费者在同一任务更新，以明确 JSON/SQL 映射保护旧协议；不把运行时简化或基线修复混入命名提交。

**Tech Stack:** Maven Wrapper、Java（POM 的 java.version=17，当前执行环境 JDK 21）、Spring Boot 4.2.0、Spring AI 2.1.0、Lombok、Reactor、Jackson 2/3、Fastjson2 2.0.66、MyBatis-Plus 3.5.18、PostgreSQL、JUnit 5。版本来自当前 POM，本计划不升级版本。

**Spec:** [Java 全项目命名审查与统一调整建议](../specs/2026-12-10-java-naming-review-design.md)。执行者必须同时阅读该文档；T01—T26、V01—V57 是目标名称的唯一清单。用户已选择本会话顺序执行；七个任务已实施，详见文末执行记录。

## Global Constraints

- “禁止防御性编程”；“一定要直白的清楚表达业务目的和逻辑”；“禁止使用var来声明java变量”。
- “本次不拆类、不合并接口、不引入 DTO/VO 层，不改异常处理、事务、业务算法。”
- “不改包结构”；保留 Entity、Mapper 和当前多数枚举不加 Enum 的风格，不为后缀新增接口。
- “Java 名可以变化，但通过当前 JSON 框架支持的映射保留旧属性。”
- “改常量 Java 名，保持字符串值和既有兼容读取；不要删除旧数据支持。”
- “SQL 列名不改”；保留 TableField/TableId 的 typeHandler、jdbcType、insertStrategy、updateStrategy、TableLogic。
- “不直接改 ConfigurationProperties 绑定属性名”；不新增两套同时可写的别名字段。具体暂缓项见覆盖表。
- “namespace/key 字段名及 @JsonPropertyOrder、Base64/SHA-256 算法不变”。
- MAX_RESPONSE_BYTES 与 MAX_TEXT_CHARS 都是 16 * 1024；现有字符截断仍按 UTF-16 code unit，字节限制仍按 UTF-8。
- “仅局部变量改名不新增镜像式测试”；新增测试仅覆盖实际协议、快照、数据库和单位边界。
- 不新增生产依赖；仅在 tool/app 缺少测试依赖时添加与 runtime/persistence 一致的 org.junit.jupiter:junit-jupiter，scope=test、版本沿用父 POM。
- 保持 startWorkFlow、getMemory、saveMemory、ask_user、read_skill 等工具注册字符串；保留异常文案、错误码和枚举成员。
- 现有三个未完成的运行时简化文档属于其他工作，不能覆盖、暂存或提交；仅按任务实际文件路径提交，禁止 git add .。

## Review Focus

1. **旧快照中的空工具范围、错误回执与跨 Run 来源**：恢复后仍保持 null 的含义、回执顺序和 originRunId/originAssistantSequence；Task 2 的 PendingToolBatchCodecTest 固定这些字段。
2. **布尔属性与 Lombok 访问器导致重复 JSON 键**：error/configured/type 等旧键仍唯一存在，新 Java 属性名不能作为额外键泄露；Task 7 的 ChatApiNamingContractTest 比较完整键集合。
3. **继承的逻辑删除列和手写 MyBatis 占位符**：改 Java 属性后查询、upsert 和软删除仍使用旧列，按账号隔离；Task 5 的 PersistenceNamingIntegrationTest 在隔离 PostgreSQL schema 上验证。
4. **嵌套 provider 配置绑定**：app.chat.providers.openrouter.model 与 summary.max-tokens 仍能绑定，不能因 record 构造参数改名失效；Task 7 的 ChatConfigurationBindingTest 固定旧配置键。
5. **中文和代理对附近的 Git 截断**：字符前缀、UTF-8 页大小与 diff 截断保持现有行为；Task 4 的 GitTextContractTest、GitChangeSetNamingContractTest 验证，不能把“明确单位”变成算法修改。

---

## 执行前提与基线证据

编写计划时在 c6d2149 执行了：

```powershell
.\mvnw.cmd -q "-DskipTests" compile
```

退出码为 1，编译停在 runtime，实际报告：

| 文件 | 已确认的既有失败 |
|---|---|
| backend/runtime/src/main/java/com/dataagent/runtime/agent/ReactAgent.java:186 | 调用 ReactLoop.run 传 4 个参数，其声明是 3 个参数 |
| backend/runtime/src/main/java/com/dataagent/runtime/workflow/NodeContext.java:60 | ReactFrame 构造调用传 4 个参数，其声明需要 5 个参数 |
| backend/runtime/src/main/java/com/dataagent/runtime/helper/ToolBatchProgress.java:45 | 引用不存在的 ConversationTranscript.TOOL_ORIGIN_SEQUENCE |

这不是命名调整引入的失败，也不是全部潜在编译问题清单：下游 app 尚未通过这一轮编译。本计划不指定恢复旧 API 或补参数的修复方案，以免改变正在演进的断点设计。

实施者在 Task 1 前必须取得能编译且现有测试通过的基线。优先接收原运行时工作完成后的提交；如果需要独立修复，作为单独的已授权任务处理，不能记作命名重构的测试失败或顺手修复。届时重新比对审查文档和源码：

- 若 Paused、ToolBatchProgress 或 ReactLoop.Outcome 已被简化删除，把对应项记录为“已被前置工作替代”，不恢复旧类。
- 若类型仍在，按本文执行改名，保持当前控制流；不能以本计划名义执行原简化方案。
- 若公共接口形状已改变，先更新本文受影响的接口和测试，再开始对应任务。

**拆分判断：** 七个任务横跨模块，但同一个 record/接口被 runtime、persistence、app 同时消费，按 Maven 模块拆成独立计划会产生不完整提交。因此保留一个命名计划，每个任务完成定义、消费者和验收的闭环。基线修复与协议迁移是独立工作，不纳入本计划。

## 文件结构与责任

以下路径缩写只用于减少长路径重复，展开后就是精确路径：

| 前缀 | 精确根路径 |
|---|---|
| M/ | backend/model/src/main/java/com/dataagent/model/ |
| R/ | backend/runtime/src/main/java/com/dataagent/runtime/ |
| P/ | backend/persistence/src/main/java/com/dataagent/persistence/ |
| T/ | backend/tool/src/main/java/com/dataagent/tool/ |
| A/ | backend/app/src/main/java/com/dataagent/app/ |
| RT/ | backend/runtime/src/test/java/com/dataagent/runtime/ |
| PT/ | backend/persistence/src/test/java/com/dataagent/persistence/ |
| TT/ | backend/tool/src/test/java/com/dataagent/tool/ |
| AT/ | backend/app/src/test/java/com/dataagent/app/ |

| 任务 | 文件职责与变化 |
|---|---|
| 1 | 存储接口、表级持久化服务、异常及应用入口改名；构造注入消费者同步 |
| 2 | model 的恢复状态、待答模型；persistence 的旧快照编解码；各层访问器消费者同步 |
| 3 | runtime 扩展、工具控制结果、工作流节点与执行内部命名；app 装配同步 |
| 4 | Git 客户端、仓库视图、草稿领域模型、输入 record；新增 tool 的有价值契约测试 |
| 5 | 持久化实体字段与 SQL 参数映射；新增 app 的数据库集成测试和仅测试配置 |
| 6 | 计算/时间/记忆/技能/指标工具命名；新增 schema/参数契约测试 |
| 7 | HTTP/SSE、账号配置视图、应用层局部变量及配置绑定保护；新增 API/配置测试 |

所有类型文件改名都在原目录完成；嵌套类型不移到独立文件。完整生产文件清单在 Spec 附录。每个任务除 Files 列出的定义文件外，必须用 rg 查清该符号在 backend、当前使用说明和启动配置中的全部消费者，一起更新；只改变引用，不借机改消费者逻辑。

**预计新增文件（仅在实施时创建）：**

- TT/git/GitTextContractTest.java
- TT/git/GitChangeSetNamingContractTest.java
- AT/persistence/PersistenceNamingIntegrationTest.java
- backend/app/src/test/resources/naming-test.properties
- TT/ToolSchemaContractTest.java
- AT/api/ChatApiNamingContractTest.java
- AT/api/ConversationViewMapperTest.java
- AT/config/ChatConfigurationBindingTest.java

既有三个测试文件保持名称。快照测试直接扩展 PT/service/PendingToolBatchCodecTest.java，不复制一套 codec 测试。

## 通用步骤与命令约定

- 先写行为刻画测试，确认旧契约在可编译基线上为绿；新 Java 名称的测试引用可以先产生“符号不存在”的编译失败，再实施符号重命名。纯改名不强造业务红灯，不修改旧预期来迎合新结果。
- 引用目标类型、record 组件的测试与代码一起改；每个任务完成后全工程 test-compile，避免只验证 -pl 子集漏掉下游。
- PowerShell 的 Maven -D 参数加引号；针对测试类执行时加 "-Dsurefire.failIfNoSpecifiedTests=false"，仅容许上游模块没有该类，目标模块报告仍必须列出目标测试且 failures/errors 为 0。
- 每个 commit 前运行 git diff --check，记录并保留用户原有暂存内容。git add 必须使用本任务实际完整文件路径（包含删除的旧类文件），随后用 git commit --only -m "下述任务消息" -- 后接同一组路径提交；不能用普通 git commit 把其他已暂存文档带入。提交后核对原有暂存文件及其 blob 未变。下文提交命令中的路径占位必须展开成实际完整路径。
- 以下“预期通过”均为实施时的验收标准，不是本次已执行结果。

```powershell
# 全部生产和测试源码编译
.\mvnw.cmd -q test-compile
# 全量单元测试；数据库集成测试另外显式启用
.\mvnw.cmd -q test
# 分模块定向测试示例
.\mvnw.cmd -q -pl backend/persistence -am test "-Dtest=PendingToolBatchCodecTest" "-Dsurefire.failIfNoSpecifiedTests=false"
```

### Task 1: 存储职责、异常及应用入口命名

**Files:**

- Rename: R/persistence/Saver.java → ConversationStore.java；CheckpointSaver.java → CheckpointStore.java。
- Rename: A/PostgresSaver.java → PostgresConversationStore.java；A/RuntimeImplApplication.java → AgentApplication.java。
- Rename: P/service/ChatCheckpointService.java → ChatCheckpointPersistenceService.java；ChatRunService.java → ChatRunPersistenceService.java；ChatSessionService.java → ChatSessionPersistenceService.java；GitFileChangeService.java → GitFileChangePersistenceService.java；HistoryMessageService.java → HistoryMessagePersistenceService.java；UserAccountService.java → UserAccountPersistenceService.java；UserRepositoryConfigService.java → UserRepositoryConfigPersistenceService.java；GitChangeSetService.java → GitChangeSetPersistenceService.java。
- Rename: P/service/GitChangeSetStore.java → PostgresGitChangeSetRepository.java；MemoryStoreService.java → PostgresMemoryStore.java；WorkflowStore.java → WorkflowInstanceStore.java。
- Rename: M/account/AccountFailure.java → AccountException.java。
- Modify: T/git/GitRepository.java（Failure）；A/account/AccountService.java（ConfigurationBlocked）；A/account/AccountExceptionHandler.java；A/config/ChatConfiguration.java；所有上述存储和异常类型消费者。
- Test: RT/extension/ExtensionLayerTest.java、RT/toolexecutor/ToolBatchExecutorTest.java、PT/service/PendingToolBatchCodecTest.java（仅更新受影响引用）。

**Interfaces:**

- Consumes: 通过基线检查的现有 Saver、CheckpointSaver、GitChangeSetRepository、MemoryStore。
- Produces: ConversationStore.begin(AccountIdentity identity, String sessionId, UserMessage question, QuestionReply feedback): RunStartContext；其余方法保留原签名、返回类型和语义，只替换声明所属类型。
- Produces: CheckpointStore.getLatest(UUID userId, String sessionId): Optional<Checkpoint>；getLatestCompleted 同参数/返回；put(UUID userId, String sessionId, String runId, CheckpointState state): Checkpoint。
- Produces: PostgresGitChangeSetRepository implements GitChangeSetRepository；PostgresMemoryStore implements MemoryStore；PostgresConversationStore implements ConversationStore。
- Produces: AccountException(int httpStatus, String code, String message)，int httpStatus()，String code()；GitRepository.GitRepositoryException 和 AccountService.RepositoryConfigurationBlockedException 保留嵌套位置、原继承关系和构造参数类型。
- 本任务不提前改参数 feedback、state 等名称；Task 2/7 按所属对象处理。表级服务的方法签名不改。

- [x] **Step 1: 在可编译基线上运行现有测试。** 执行 .\mvnw.cmd -q test，确认 3 个现有测试类实际执行且 failures/errors=0；基线仍失败则记录并停止代码实施。
- [x] **Step 2: 按 T01—T06、T08 执行定义及全部消费者的符号重命名。** V21 的 status/httpStatus、V29/V30 依赖字段随本批完成；业务 tool.GitChangeSetService 保留。原显式 Bean 名 gitChangeSetPersistenceService 保留，其余默认 Bean 名随新类型生成，不保留别名壳。
- [x] **Step 3: 验证编译及回归。** 执行 .\mvnw.cmd -q test；预期全 reactor 成功且原三个测试类通过。这里不为类名/字段名写反射式镜像测试；真实 Bean 装配由 Task 5 的集成测试验证。
- [x] **Step 4: 提交本批改名。** 检查 staged 文件后执行 git commit --only -m "refactor: clarify conversation and persistence names" -- <本任务完整文件路径>。

### Task 2: 恢复状态命名及旧快照契约

**Files:**

- Modify: M/chat/PendingQuestion.java、PendingToolBatch.java、QuestionReply.java；M/persistence/CheckpointState.java、RunStartContext.java；M/workflow/WorkflowSnapshot.java、WorkflowBinding.java。
- Rename: P/service/CheckpointJson.java → CheckpointJsonCodec.java。
- Modify: P/service/WorkflowInstanceStore.java、ChatCheckpointPersistenceService.java、HistoryMessagePersistenceService.java；R/agent/AgentState.java、ReactLoop.java；R/workflow/NodeContext.java；A/PostgresConversationStore.java、A/workflow/WorkflowChatRuntime.java、DbtModelingWorkflow.java；T/chat/AskUserTool.java；全部恢复状态调用方。
- Test: PT/service/PendingToolBatchCodecTest.java。

**Interfaces（嵌套位置保持）：**

```java
record PendingQuestion(String toolCallId, String questionText,
        List<String> answerOptions, String questionKind, List<String> allowedActions)
record QuestionReply(String toolCallId, String selectedAction)
record PendingToolBatch(PendingQuestion pendingQuestion, List<ToolResultPart> completedReceipts,
        List<String> allowedToolNames, String originRunId, int originAssistantMessageSequence)
record CheckpointState(AgentExecutionState executionState, Map<String, Object> businessData)
// CheckpointState 内
record AgentExecutionState(List<Message> messages, PendingToolBatch pendingToolBatch)
record WorkflowSnapshot(String workflowName, int definitionVersion, String nodeId, String nodeVisitId,
        Map<String, Object> businessData, WorkflowReactState activeReactState,
        PendingQuestion pendingQuestion, WorkflowUserAnswer answer)
// WorkflowSnapshot 内
record WorkflowReactState(String nodeVisitId, String agentName, List<Message> messages,
        int modelIterationCount, PendingToolBatch pendingToolBatch)
record WorkflowUserAnswer(QuestionReply questionReply, String answerText, String receivedAt)
record WorkflowBinding(String workflowInstanceId, long instanceVersion, WorkflowSnapshot snapshot)
```

- Consumes: Task 1 的存储类型；保留原 record 辅助构造器、验证方法和复制行为。
- Produces: RunStartContext.getCheckpointState() / getWorkflowBinding()；AgentState.pendingToolBatch() / setPendingToolBatch(PendingToolBatch pendingToolBatch)；其余参数名按 V02/V06/V07 同步。
- Produces: CheckpointJsonCodec.RestoredToolBatch(List<Message> messages, PendingToolBatch batch)，访问器仍是 messages()/batch()，Spec 没有要求把 batch() 改名。
- Produces: CheckpointJsonCodec.encodePendingBatch(PendingToolBatch batch): JSONObject，decodePendingBatch(JSONObject stored, List<Message> messages): RestoredToolBatch；WorkflowInstanceStore.encodeSnapshot(WorkflowSnapshot snapshot): String、decodeSnapshot(String workflowName, int definitionVersion, String workflowSnapshotJson): WorkflowSnapshot。

**编解码决策：** model 不新增 Fastjson2 依赖。PendingQuestion/QuestionReply 的公开旧键用现有 Jackson @JsonProperty 固定。persistence 对这两个类型和 WorkflowUserAnswer 改为显式 JSONObject 编解码，避免依赖 Fastjson 自动识别 Jackson 注解。辅助方法在 CheckpointJsonCodec 中使用包级 static：encodeQuestion(PendingQuestion)、decodeQuestion(JSONObject)、encodeReply(QuestionReply)、decodeReply(JSONObject)、encodeAnswer(WorkflowUserAnswer)、decodeAnswer(JSONObject)；返回类型分别 JSONObject/对应 record。这些方法只处理非 null 对象，可选节点在现有调用点保留 null 分支，不新增 fallback。

- [x] **Step 1: 扩展旧格式契约测试。** 在现有测试中追加 fixedWireKeysSurviveRenaming 和 workflowAnswerUsesLegacyKeys；保留现有旧 metadata、缺失 allowedToolNames 和错误回执测试。输入使用 call-2、问题“选哪个分支？”、选项 main/dev、kind=review、actions=[commit,revise]，answer 的 action=revise、text=“改日期口径”、receivedAt=2026-12-10T01:00:00Z。改名前先用旧访问器确认语义基线，再将 Java 引用改为上面的目标名。

  固定断言（stored 来自 encodePendingBatch，questionJson 是 stored.question；answerJson 来自 encodeSnapshot 的 answer）：
  ```java
  assertEquals(Set.of("question", "completedPrefix", "allowedToolNames",
          "originRunId", "originAssistantSequence"), stored.keySet());
  assertEquals(Set.of("toolCallId", "question", "options", "kind", "actions"), questionJson.keySet());
  assertEquals("run-1", stored.getString("originRunId"));
  assertEquals(3, stored.getIntValue("originAssistantSequence"));
  assertEquals(Set.of("feedback", "text", "receivedAt"), answerJson.keySet());
  assertEquals("revise", answerJson.getJSONObject("feedback").getString("action"));
  assertEquals("改日期口径", decoded.answer().answerText());
  assertEquals("revise", decoded.answer().questionReply().selectedAction());
  ```
  同时断言旧快照 null 范围仍为 null；前序 call-1 的 isError=true、文本“失败”、位置 0 不变；ask_user 仍在索引 1、git_read 在索引 2。不能只做新编码器到新解码器的自循环。
- [x] **Step 2: 运行定向测试观察目标符号的编译失败。** 使用通用定向命令；失败原因应为新访问器/类型尚未存在，不能接受基线旧错误充当红灯。
- [x] **Step 3: 实施 T10/T13、V01 的 PendingToolBatch 部分、V02—V07 的状态部分、V28/V49。** 显式 JSON 外层键保持 Spec 第 8 节值；更新 workflowQuestion 等所有自动序列化/反序列化调用点。WorkflowBinding 组件改名时更新 WorkflowInstanceStore；实体字段留到 Task 5。
- [x] **Step 4: 验证旧、新快照和全工程编译。** 运行 PendingToolBatchCodecTest 及 .\mvnw.cmd -q test-compile；目标测试全部通过，旧 fixture 不因改名而修改其 JSON 键。
- [x] **Step 5: 提交快照边界改名。** git commit --only -m "refactor: name recovery state while preserving stored JSON" -- <本任务完整文件路径>。

### Task 3: 运行时、扩展与工作流节点命名

**Files:**

- Modify: R/agent/ReactAgent.java、ReactLoop.java、AgentState.java、ModelRequest.java、ReactIterationLimitException.java；R/toolexecutor/ToolInvocation.java、ToolBatchOutcome.java、ToolCallOutcome.java、ToolCallLifecycle.java、ToolBatchExecutor.java、ToolCallLifecycleListener.java。
- Rename: R/workflow/AbstractWorkflowGraph.java → AbstractWorkflowDefinition.java；NodeContext.java → WorkflowNodeContext.java；R/helper/AgentRunHelper.java → AgentRunSupport.java；SummarizationHelper.java → ConversationSummarySupport.java；R/interceptor/SkillsInterceptor.java → SkillCatalogInterceptor.java。
- Modify: R/workflow/WorkflowGraph.java、WorkflowDriver.java；R/helper/ConversationTranscript.java；R/hook/AgentHook.java、ModelHook.java、SummarizationHook.java；R/interceptor/ModelInterceptor.java、ToolInterceptor.java、InterceptorChain.java；R/persistence/ConversationStore.java。
- Rename if retained: R/helper/ToolBatchProgress.java → LegacyToolBatchMetadata.java；WorkflowNodeContext.Paused → WorkflowPausedException（只在前置工作未删除时）。
- Rename: M/agent/AgentEventTypeEnum.java → AgentEventType.java；Modify: M/agent/AgentRunContext.java；A/config/ChatConfiguration.java、A/workflow/WorkflowChatRuntime.java、DbtModelingWorkflow.java、A/PostgresConversationStore.java、A/api/ChatController.java（访问器/类型引用）。
- Test: RT/extension/ExtensionLayerTest.java、RT/toolexecutor/ToolBatchExecutorTest.java、PT/service/PendingToolBatchCodecTest.java。

**Interfaces:**

- Consumes: Task 2 的 PendingToolBatch/WorkflowReactState/WorkflowUserAnswer/AgentExecutionState。
- Produces: ModelRequest.getRunContext(): AgentRunContext；Builder.runContext(AgentRunContext): Builder；ToolInvocation(toolCall, runContext, agentState)；withArguments(String argumentsJson): ToolInvocation。
- Produces: ToolBatchOutcome.Completed(List<ToolResultPart> completedReceipts)；AwaitingUserInput(AssistantMessage.ToolCall call, PendingQuestion pendingQuestion, List<ToolResultPart> completedReceipts)；WorkflowHandoff(AssistantMessage.ToolCall call, String workflowName, String confirmedRequest, List<ToolResultPart> completedReceipts)。call 组件未在 Spec 要求统一，不自行扩大。
- Produces: ToolCallOutcome(ToolInvocation invocation, CompletionStatus completionStatus, ToolResultPart receipt, Long durationMs, Throwable failure)，三个枚举值不变；ToolCallLifecycle 的第三组件是 ObjLongConsumer<ToolResultPart> receiptWriter。
- Produces: WorkflowNodeContext.ReactNodeOutcome(String answerText, WorkflowReactState activeReactState, PendingQuestion pendingQuestion)；ReactNodeRunner 的 run 保持前置基线中的参数个数与行为，仅换类型/参数名。当前冲突必须已在前置工作解决，不由本任务选择删参。
- Produces: ReactAgent.Builder.agentName(String)、chatModel(ChatModel)、nodeInstructionTemplate(String)、outputDataKey(String)、maxModelIterations(int)，均返回 Builder；对应 ReactAgent 访问器同步。AgentRunContext.withModelIteration(int)、withAssistantMessageSequence(int) 返回 AgentRunContext。
- Produces: ConversationTranscript.ASSISTANT_MESSAGE_SEQUENCE 的值仍是 assistantMessageSequence。

- [x] **Step 1: 将现有扩展和批次测试切换到目标接口。** 保留原顺序断言；例如 Completed.completedReceipts 的 ID 顺序是 c1/c2，AwaitingUserInput.pendingQuestion.toolCallId=c2，暂停前仅 c1 落库，WorkflowHandoff 后 trailingToolExecuted=false，存储失败抛出同一 storageFailure。
  ```java
  assertEquals(List.of("c1", "c2"), completed.completedReceipts().stream().map(ToolResultPart::id).toList());
  assertEquals(CompletionStatus.RECEIPT_COMMITTED, outcomes.get(0).completionStatus());
  assertEquals("c2", paused.pendingQuestion().toolCallId());
  assertFalse(trailingToolExecuted.get());
  assertSame(storageFailure, thrown);
  ```
  每个断言保留在原所属场景，不拼成一个不存在上下文的测试；V57 的测试变量改名也在本步完成。
- [x] **Step 2: 执行 runtime 定向测试。** .\mvnw.cmd -q -pl backend/runtime -am test "-Dtest=ToolBatchExecutorTest,ExtensionLayerTest" "-Dsurefire.failIfNoSpecifiedTests=false"；此时预期仅因目标名字不存在而编译失败。
- [x] **Step 3: 按 T07、T14—T20、V08—V16、V32—V35 的 runtime 部分、V42—V45、V56/V57 实施。** 改定义与全部消费者；保留 afterHooks 顺序、控制工具绕过拦截器、回执提交时机、publicIteration 累计方式和暂停实现。
- [x] **Step 4: 验证 runtime 测试和全工程测试编译。** 两个测试类通过，再运行 .\mvnw.cmd -q test-compile；不得因删掉原断言或把状态一律改成成功而通过。
- [x] **Step 5: 提交运行时命名。** git commit --only -m "refactor: clarify runtime and workflow naming" -- <本任务完整文件路径>。

### Task 4: Git 类型、草稿与计量单位命名

**Files:**

- Rename: T/git/GiteaTool.java → AbstractGiteaTool.java。
- Modify: T/git/GiteaClient.java、GitRepository.java、GitText.java、GitChangeSetService.java、GitRepositoryFactory.java、GitToolContext.java；GitBeginEditTool.java、GitBranchesTool.java、GitCommitTool.java、GitDiffTool.java、GitDiscardTool.java、GitEditTool.java、GitListTool.java、GitReadTool.java、GitSearchTool.java。
- Modify: M/git/GitChangeSet.java、GitChangeSetRepository.java；P/service/PostgresGitChangeSetRepository.java；A/workflow/DbtModelingWorkflow.java、A/account/AccountService.java（异常/领域访问器）。
- Modify: backend/tool/pom.xml（首次添加 JUnit test 依赖）。
- Create/Test: TT/git/GitTextContractTest.java、GitChangeSetNamingContractTest.java。

**Interfaces:**

- Consumes: Task 1 的 GitRepository.GitRepositoryException、GitChangeSetRepository。
- Produces: GiteaClient.GitTreeEntry(String path, String type, String objectSha)、GitCommitResult(String commitSha, String commitUrl)；GitRepository.RepositoryBranch(String repositoryName, String branchName)；RepositorySnapshot.baseCommitSha。
- Produces: GitChangeSet 的 getChangeSetId/getRepositoryName/getBranchName/getFileChangesByPath/getCommittedCommitSha 及对应 setter；Status 与 FileChange 不变。
- Produces: GitText.ScannedLine(int lineNumber, String text, boolean prefixTruncated, String matchExcerpt)；scan(InputStream input, String query, Consumer<ScannedLine> consumer): void throws IOException。
- Produces: GitText.MAX_RESPONSE_BYTES=16384、MAX_TEXT_CHARS=16384、MATCH_CONTEXT_CHARS=120；UTF-8 页与字符缓冲分别使用正确常量。
- 所有 Git 输入 record 按 T25 改 XxxArguments，组件 path/branch/query 等保留；私有辅助类型按 T21—T23，不拆文件。

- [x] **Step 1: 写字符和草稿契约测试并先在旧名基线上通过。** GitTextContractTest 增加 chinesePrefixUsesUtf16Units、surrogatePairIsNotCutByScanner、crlfCountsAsOneLine；GitChangeSetNamingContractTest 增加 diffKeepsLegacyKeysAndCharacterLimit、readRejectsLineExceedingUtf8Limit。测试使用内存实现 GitChangeSetRepository，仅返回固定草稿，禁止调用 Gitea。
  ```java
  assertEquals(16384, scanned.text().length()); // "中".repeat(16385) 扫描所得唯一行
  assertTrue(scanned.prefixTruncated());
  assertEquals(16383, surrogateLine.text().length()); // "a".repeat(16383) + "😀x"
  assertFalse(Character.isHighSurrogate(surrogateLine.text().charAt(16382)));
  assertEquals(List.of(1, 2), lines.stream().map(GitText.ScannedLine::lineNumber).toList()); // "甲\r\n乙\n"
  assertTrue((Boolean) diffEntry.get("truncated"));
  assertEquals(16384, ((String) diffEntry.get("diff")).length()); // originalContent=""，currentContent="中".repeat(20000)
  assertEquals("owner/repo", diffResult.get("repository"));
  assertEquals("main", diffResult.get("branch"));
  ```
  上面是改名后的断言；初次基线用原访问器。另通过 RepositorySnapshot.read 的本地草稿覆盖读取 "中".repeat(6000)，保持单行超过 UTF-8 16KiB 时抛 LINE_TOO_LONG；测试夹具提供本地 HTTP 返回空树，禁止访问真实远端。
- [x] **Step 2: 运行测试记录基线，再把测试引用切换到目标类型。** .\mvnw.cmd -q -pl backend/tool -am test "-Dtest=GitTextContractTest,GitChangeSetNamingContractTest" "-Dsurefire.failIfNoSpecifiedTests=false"；目标类型尚未改名前预期符号错误。
- [x] **Step 3: 按 T09 的 Git 部分、T21—T23、T25 的 Git 部分、V27 的领域模型部分、V31、V34—V41 的 Git 部分、V53 实施。** 常量拆分只改名字和用途引用，不更改数值及算法；describe/result 返回的 repository/branch/committedSha 等 JSON 键不变。持久层实体原 getter 在 Task 5 前保持，适配代码只换领域侧。
- [x] **Step 4: 验证新旧边界。** 运行上述 tool 测试和全工程 test-compile；测试必须断言字符与字节不同，不能全部换成 ASCII 让单位错误失去覆盖。
- [x] **Step 5: 提交 Git 命名。** git commit --only -m "refactor: name Git state and size units explicitly" -- <本任务完整文件路径>。

### Task 5: 实体字段映射、逻辑删除与记忆键

**Files:**

- Modify: P/entity/BaseEntity.java、UserAccountEntity.java、UserRepositoryConfigEntity.java、ChatCheckpointEntity.java、WorkflowInstanceEntity.java、HistoryMessageEntity.java、MemoryItemEntity.java、GitChangeSetEntity.java、GitFileChangeEntity.java。
- Modify: P/mapper/MemoryItemMapper.java、GitChangeSetMapper.java；上述实体的全部 service LambdaQueryWrapper/method reference；P/JsonbTypeHandler.java、UuidTypeHandler.java；A/PostgresConversationStore.java、account/AccountService.java、security/AccountUserDetailsService.java。
- Modify: backend/app/pom.xml（首次添加 JUnit test 依赖）。
- Create/Test: AT/persistence/PersistenceNamingIntegrationTest.java。
- Create: backend/app/src/test/resources/naming-test.properties（仅测试配置，不引用 .env 或生产 application.properties）。

**Interfaces:**

- Consumes: Task 1 服务类型和 Task 4 GitChangeSet 访问器；改名后的服务方法签名保持不变。
- Produces: V22—V27 所列实体字段的 Lombok 访问器；保留数据库列，尤其 @TableId("pk_id") 对 memoryItemId、@TableId("file_id") 对 fileChangeId、@TableField("is_deleted") 对 deleted、@TableField("\"timestamp\"") 对 occurredAt。
- Produces: MemoryItemMapper.upsert(MemoryItemEntity item) 的占位符对应 encodedMemoryKey、memoryKeyHash、memoryKey；SQL 仍 INSERT id/id_hash/key_name。GitChangeSetMapper.saveChangeSet 使用 repositoryName、branchName、committedCommitSha 等新 Java 属性。
- 测试入口为普通 JUnit 类，以 -Dnaming.db.tests=true 显式启用；未启用时跳过，启用后缺少 NAMING_TEST_JDBC_URL / NAMING_TEST_DB_USER / NAMING_TEST_DB_PASSWORD 必须失败，不可跳过。

**隔离数据库测试决策：** 使用执行环境提供的专用 PostgreSQL 测试库；每次创建 naming_test_ 加随机 UUID 的 schema，仅迁移、写入和清理这个 schema。使用现有 JDBC/Flyway/SpringApplication，不新增 H2、Testcontainers 或生产兼容代码。测试配置设置 web-application-type=none、独立 spring.config.location、datasource schema 与 flyway.schemas/default-schema，并显式给测试所需的 app.chat.max-iterations=100、max-tokens-before-summary=4000、messages-to-keep=20、Gitea URL=http://127.0.0.1:1/api/v1、metric-platform URL=http://127.0.0.1:1；模型密钥和 token-encryption-key 留空。Flyway 的 bootstrapAdminPasswordHash 用测试内 BCryptPasswordEncoder 生成测试密码哈希，不读取实际凭据。最后关闭上下文，再删除本次创建的 schema。

- [x] **Step 1: 写集成行为刻画测试。** 新增 oldColumnsAndSoftDeleteRemainUsable、memoryKeyEncodingIsStable、renamedServicesWireWithoutDuplicateBeans 三个测试方法。旧名时先通过，随后只改 Java setter/getter，不改 SQL 断言。
  - 建两个测试用户；创建会话、Run、checkpoint、workflow_instance、草稿及文件，再通过 Mapper/Service 查询原值。新增 JSON 字段保存非空对象；assertEquals("plan", 读回快照节点)，assertEquals(3, 读回原助手消息序号)，两个账号同名 memoryKey 的值不串。
  - 通过 MyBatis 删除 user_account、user_repository_config 及至少一个继承 BaseEntity 的 chat_session；JDBC 查旧表断言 is_deleted=true、deleted_at 非空，而 Mapper 查询不再返回该行。每个对象使用独立测试用户避免级联删除干扰。
  - MemoryStore.put 对 namespace=[users,local-user,memories]、key=preferences 写两次；旧列 id_hash 对应的行数仍为 1，value_json 是第二个值。
  ```java
  assertEquals("eyJuYW1lc3BhY2UiOlsidXNlcnMiLCJsb2NhbC11c2VyIiwibWVtb3JpZXMiXSwia2V5IjoicHJlZmVyZW5jZXMifQ==", storedEncodedKey);
  assertEquals("80c44c5337e348365f1b058ff0e3a7448ed592d38023196937c95a3d99c18d31", storedKeyHash);
  assertEquals(1, context.getBeansOfType(ConversationStore.class).size());
  assertEquals(1, context.getBeansOfType(GitChangeSetRepository.class).size());
  assertEquals(1, context.getBeansOfType(MemoryStore.class).size());
  ```
  同时验证 tool.GitChangeSetService 与 GitChangeSetPersistenceService 都可注入，显式 gitChangeSetPersistenceService Bean 存在。
- [x] **Step 2: 显式运行数据库测试。** .\mvnw.cmd -q -pl backend/app -am test "-Dtest=PersistenceNamingIntegrationTest" "-Dsurefire.failIfNoSpecifiedTests=false" "-Dnaming.db.tests=true"；基线预期 3 个测试执行并通过，非 3 个跳过。没有测试库时，该任务验收保持未完成。
- [x] **Step 3: 实施 V22—V27 实体部分、V49 持久层局部变量、V55 及对应 V35。** 先添加明确旧列映射，保留原策略，再改 Java 字段和全部手写 SQL 的属性占位符。不改 Flyway SQL 文件，不重新计算已存记忆键。
- [x] **Step 4: 再运行集成测试及 PendingToolBatchCodecTest。** 必须和改名前使用相同 SQL/JSON 预期；验证非空 JSONB、逻辑删除触发器、upsert、账号隔离和 Bean 装配。
- [x] **Step 5: 提交实体映射改名。** git commit --only -m "refactor: clarify entity names without changing database columns" -- <本任务完整文件路径>。

### Task 6: 其他工具的参数与业务词汇

**Files:**

- Rename: T/metric/DeployedQueryTool.java → AbstractDeployedQueryTool.java；T/memory/MemoryTools.java → MemoryToolConfiguration.java。
- Modify: T/CalculateTool.java、CurrentTimeTool.java、ConvertTimeZoneTool.java、DaysBetweenTool.java；T/chat/AskUserTool.java；T/workflow/StartWorkflowTool.java；T/skills/FileSystemSkillRegistry.java、ReadSkillTool.java；T/metric/QueryMetricsTool.java、QuerySqlTool.java。
- Modify: R/toolexecutor/ToolBatchExecutor.java（StartWorkflowArguments 访问器）；A/config/ChatConfiguration.java（工具构造参数名）。
- Create/Test: TT/ToolSchemaContractTest.java；复用 Task 4 已加入的 JUnit 依赖。

**Interfaces:**

- Consumes: Task 2 PendingQuestion 及 Task 3 控制结果；所有 ToolCallback 的公开 call(String)/call(String, ToolContext) 签名保留。
- Produces: T24 的 CalculateArguments、CurrentTimeArguments、ConvertTimeZoneArguments、DaysBetweenArguments；ReadSkillArguments；MemoryToolConfiguration.GetMemoryArguments、SaveMemoryArguments；StartWorkflowTool.StartWorkflowArguments(String workflowName, String confirmedRequest)。
- Produces: StartWorkflowTool.parseSelection(String argumentsJson): StartWorkflowArguments；解析使用旧 workflow/request 键。不把校验后内部 record 自动暴露为新 schema。
- Produces: FileSystemSkillRegistry 的资源声明 Stream<Path> skillDirectories，文件读取与排序行为保持。

- [x] **Step 1: 写工具定义契约测试。** ToolSchemaContractTest 使用实际 ToolDefinition，解析 inputSchema；不要按新 record 名重新生成“期望 schema”。为下面工具断言注册名、properties.keySet 和改名前的 required 集合完全相同：

  | 工具 | 必须保留的属性 |
  |---|---|
  | calculate | operation,left,right；operation 枚举 ADD/SUBTRACT/MULTIPLY/DIVIDE |
  | current_time / convert_time_zone / days_between | zone / dateTime,targetZone / startDate,endDate |
  | git_begin_edit / git_branches / git_commit | branch / page / message |
  | git_diff / git_discard / git_edit | path / path / path,operation,oldText,newText |
  | git_list / git_read / git_search | branch,path,offset / branch,path,startLine,endLine / branch,query,target,path,offset |
  | read_skill | skill_name |
  | getMemory / saveMemory | namespace,key / namespace,key,value |
  | ask_user / startWorkFlow | question,options / workflow,request |

  required 的固定预期：calculate={operation,left,right}；current_time={zone}；convert_time_zone={dateTime,targetZone}；days_between={startDate,endDate}；git_begin_edit={branch}；git_branches/git_diff/git_discard={}；git_commit={message}；git_edit={path,operation}；git_list={branch}；git_read={branch,path}；git_search={branch,query}；read_skill={skill_name}；getMemory={namespace,key}；saveMemory={namespace,key,value}；ask_user={question}；startWorkFlow={workflow,request}。先与基线实际 schema 核对，若框架输出不同则查明原因再更新预期，不能在测试运行时用同一个生成器计算 expected。用 tool 已有 Jackson 解析 JSON，遍历 properties 的键形成 readSkillPropertyNames 等 Set，不新增 Fastjson2 依赖。
  ```java
  assertEquals("read_skill", readSkillTool.getToolDefinition().name());
  assertEquals(Set.of("skill_name"), readSkillPropertyNames);
  assertEquals("dbt", selection.workflowName()); // parseSelection("{\"workflow\":\"dbt\",\"request\":\"建模\"}")
  assertEquals("建模", selection.confirmedRequest());
  assertEquals("startWorkFlow", startWorkflowTool.getToolDefinition().name());
  ```
  使用临时技能目录和只用于定义检查的内存依赖，不访问 Gitea/模型/指标平台。MemoryToolConfiguration 为包级类，测试通过 AnnotationConfigApplicationContext 按包扫描取得其 FunctionToolCallback Bean，无需提高生产可见性。
- [x] **Step 2: 在改名前运行 schema 测试。** .\mvnw.cmd -q -pl backend/tool -am test "-Dtest=ToolSchemaContractTest" "-Dsurefire.failIfNoSpecifiedTests=false"；StartWorkflowArguments 的新访问器断言可在改名阶段切换，其余外部契约测试应先为绿。
- [x] **Step 3: 按 T09 的非 Git 部分、T24、T25 的 ReadSkill 部分、T26、V50—V52 及对应 V35 实施。** 指标查询仅改内部 buildId/platformTokenProvider/dimensionOptionIdsByPath 等变量，哈希输入数组、排序、SQL 请求字段和请求路径保持。FileSystemSkillRegistry 的 var 仅替换为明确的 Stream<Path>。
- [x] **Step 4: 验证工具与 runtime。** 运行 ToolSchemaContractTest、ToolBatchExecutorTest、ExtensionLayerTest；query_metrics/query_sql 使用现有静态 schema 文件，确认文件无改动；执行全工程 test-compile。
- [x] **Step 5: 提交工具命名。** git commit --only -m "refactor: unify tool argument and dependency names" -- <本任务完整文件路径>。

### Task 7: API、账号视图、配置与最终核对

**Files:**

- Modify: M/agent/AgentEvent.java、AgentToolCall.java；M/api/ChatRequest.java、ChatConfigResponse.java；M/persistence/ConversationSnapshot.java；M/account/AccountToolContext.java；M/config/ChatProperties.java、SummaryModelProperties.java。
- Modify: A/account/AccountService.java、AccountController.java、AuthenticationController.java、AccountExceptionHandler.java、TokenCipher.java；A/security/AccountUserDetailsService.java、SecurityConfiguration.java；A/api/ChatController.java、ChatService.java、ConversationViewMapper.java；A/config/ChatConfiguration.java；A/workflow/WorkflowChatRuntime.java、DbtModelingWorkflow.java。
- Modify: T/git/GitRepository.java、GitRepositoryFactory.java、GitToolContext.java；T/memory/MemoryToolConfiguration.java；T/metric/AbstractDeployedQueryTool.java、QueryMetricsTool.java、QuerySqlTool.java（AccountToolContext 新组件消费者）。
- Create/Test: AT/api/ChatApiNamingContractTest.java、ConversationViewMapperTest.java、AT/config/ChatConfigurationBindingTest.java。
- Modify docs if referenced: docs/agent-extensions.md、docs/skills.md、docs/multi-account-operations.md（只同步当前类型示例）；本计划的覆盖表回填结果，不重写历史设计文档。

**Interfaces:**

- Consumes: Task 1—6 的最终类型/访问器。
- Produces: AccountService.AccountProfileResponse(UUID userId, String username)；RepositoryConfigurationResponse(String repositoryName, boolean giteaTokenConfigured, boolean platformTokenConfigured, long configVersion, Instant updatedAt)；RepositoryConfigurationBlocker(String sessionId, String title, String repositoryName, String status)。
- Produces: AccountController.RepositoryConfigurationRequest(String repositoryInput, String giteaToken, Long expectedConfigVersion)；PlatformTokenUpdateRequest(String platformToken, Long expectedConfigVersion)；AuthenticationController.RegistrationRequest(String username, String password)。
- Produces: AccountToolContext(UUID userId, String repositoryName, String giteaToken, long configVersion, String credentialErrorMessage)，TOOL_CONTEXT_KEY="account"；保留凭据 toString 脱敏。
- Produces: AgentEvent.getEventType；AgentToolCall.getResultText/isToolExecutionFailed；ChatRequest.getQuestionReply；ChatConfigResponse.isModelConfigured/getModelName/getModelBaseUrl/getMaxModelIterations/getAvailableTools；ConversationSnapshot.getConversationSummary。对应旧 JSON 键固定。
- **暂缓字段（不生成别名）：** ChatProperties.provider/model/maxIterations/providers、ChatProperties.ModelEndpoint.model、SummaryModelProperties.provider/model/maxTokens 均保留原 Java 绑定属性名；只将 Protocol 类型名改为 ModelApiProtocol，并改内部参数/局部变量。ModelEndpoint 是 providers Map 的绑定值，其 model 构造参数也不能直接改。这落实 V18/V19 的暂缓要求，不算遗漏。

- [x] **Step 1: 编写公开 JSON、视图与配置刻画测试。** ChatApiNamingContractTest 定义 toolAndEventKeepLegacyKeys、configurationKeepsLegacyKeys、chatRequestReadsLegacyFeedback、accountRequestsAndResponsesKeepLegacyKeys；ChatConfigurationBindingTest 定义 nestedProviderAndSummaryKeepOriginalBindingKeys。API 测试用实际 Jackson 3 JsonMapper，并对 SecurityConfiguration 使用的 Jackson 2 ObjectMapper 单独验证账号响应；不以“只有一套 mapper 通过”替代全部出口。
  ```java
  assertEquals(Set.of("id", "name", "arguments", "result", "error", "durationMs"), toolJson.keySet());
  assertEquals("失败", toolJson.get("result"));
  assertEquals(Boolean.TRUE, toolJson.get("error"));
  assertEquals(Set.of("type", "sessionId", "iteration", "text", "tool", "status"), eventWithoutQuestion.keySet());
  assertEquals("TOOL_COMPLETED", eventWithoutQuestion.get("type"));
  assertEquals(Set.of("configured", "model", "baseUrl", "maxIterations", "missing", "tools"), configJson.keySet());
  assertEquals("call-2", decodedRequest.getQuestionReply().toolCallId());
  assertEquals("revise", decodedRequest.getQuestionReply().selectedAction());
  ```
  固定旧 ChatRequest 输入为 {"sessionId":"s1","message":"修改","feedback":{"toolCallId":"call-2","action":"revise"}}；账号请求 repository="https://git.example/owner/repo"、token="test-token"、expectedVersion=3，对新 Java 组件赋值正确且再次序列化仍仅旧键。PendingQuestion 的 question/options/kind/actions 和 null pendingQuestion 的省略行为保持。

  ConversationViewMapperTest 增加 receiptMatchesOriginRunAndAssistantSequence：两个 Run 都包含 toolCallId=c1，但助手消息序号分别 1/3；跨 Run 回执的 runtime.toolOriginRun 指回 r1、assistantMessageSequence=1。断言只有 r1 的该调用显示对应结果，另一个不被误配。再保留旧纯文本待答问题的兼容展示用例。

  ChatConfigurationBindingTest 使用 Spring Boot Binder 与 MapConfigurationPropertySource，提供下列固定测试配置（不读取真实文件）：
  ```properties
  app.chat.provider=openrouter
  app.chat.model=chat-override
  app.chat.max-iterations=37
  app.chat.providers.openrouter.protocol=chat-completions
  app.chat.providers.openrouter.base-url=https://model.example/v1
  app.chat.providers.openrouter.api-key=test-key
  app.chat.providers.openrouter.model=provider-default
  app.chat.summary.provider=openrouter
  app.chat.summary.model=summary-model
  app.chat.summary.max-tokens=4096
  ```
  断言 chatEndpoint().model()=chat-override、providers.openrouter.model=provider-default、summaryEndpoint().model()=summary-model、getMaxIterations()=37、getSummary().getMaxTokens()=4096、protocol=CHAT_COMPLETIONS。使用原绑定属性访问器，不能让测试依赖暂缓的新字段。
- [x] **Step 2: 运行旧契约基线，再切换测试中的目标 Java 名。** .\mvnw.cmd -q -pl backend/app -am test "-Dtest=ChatApiNamingContractTest,ConversationViewMapperTest,ChatConfigurationBindingTest" "-Dsurefire.failIfNoSpecifiedTests=false"；目标访问器切换后、代码修改前预期符号编译失败。
- [x] **Step 3: 实施 T11/T12、V06 的 ChatRequest 部分、V17—V21 的剩余项、V32—V35 的应用层部分、V46—V48、V54。** 字段与 record 组件用 @JsonProperty 固定旧名；对 Lombok 生成访问器验证无重复键。依赖字段按实际类型命名；业务 Map 中 feedback/result/approval/reviewAction 不改。
- [x] **Step 4: 验证 API、配置、全量测试及数据库集成。** 运行上述定向测试、.\mvnw.cmd -q test、Task 5 显式数据库测试。确认新测试非 0 个执行；本轮不需要真实模型、Gitea 或指标平台。
- [x] **Step 5: 核对所有清单与改名残留。** 逐项核对下方 83 个 ID；rg 搜索旧类型名只允许出现在历史文档、旧协议字面量或明确暂缓项；rg -n '\bvar\b' backend -g '*.java' 应无变量声明命中。检查 git diff：前端、Flyway、工具 schema、生产 POM 版本和业务字符串未改；tests 的必要 POM 依赖除外。
- [x] **Step 6: 更新当前使用说明并提交最后一批。** git diff --check 后执行 git commit --only -m "refactor: clarify API names and preserve wire contracts" -- <本任务完整文件路径>。交付报告逐项列出已完成、因前置工作替代、按设计暂缓三类结果，不能把暂缓字段宣称已改。

## Spec 覆盖表

每项在下表有且只有一行；多任务项按对象边界分配，不能重复执行同一字段改名。全部目标名称以 Spec 为准，本文接口用于消除任务之间的歧义。

| Spec ID | 负责的 Task 与边界 | 执行结果 |
|---|---|---|
| T01 | 1 | 已完成 |
| T02 | 1 | 已完成 |
| T03 | 1 | 已完成 |
| T04 | 1 | 已完成 |
| T05 | 1 | 已完成 |
| T06 | 1 | 已完成 |
| T07 | 3（若保留） | 已完成 |
| T08 | 1 | 已完成 |
| T09 | 4（Git）/6（其余） | 已完成 |
| T10 | 2 | 已完成 |
| T11 | 7 | 已完成 |
| T12 | 7 | 已完成 |
| T13 | 2 | 已完成 |
| T14 | 3（Outcome 若保留） | 已完成 |
| T15 | 3 | 已完成 |
| T16 | 3 | 已完成 |
| T17 | 3 | 已完成 |
| T18 | 3（仍存在的职责） | 已完成 |
| T19 | 3（若保留） | 已完成 |
| T20 | 3 | 已完成 |
| T21 | 4 | 已完成 |
| T22 | 4 | 已完成 |
| T23 | 4 | 已完成 |
| T24 | 6 | 已完成 |
| T25 | 4（Git）/6（ReadSkill） | 已完成 |
| T26 | 6 | 已完成 |
| V01 | 2（PendingToolBatch）/3（Outcome） | 已完成 |
| V02 | 2 | 已完成 |
| V03 | 2 | 已完成 |
| V04 | 2 | 已完成 |
| V05 | 2（Binding）/3（Graph） | 已完成 |
| V06 | 2（状态参数）/7（ChatRequest） | 已完成 |
| V07 | 2 | 已完成 |
| V08 | 3 | 已完成 |
| V09 | 3 | 已完成 |
| V10 | 3 | 已完成 |
| V11 | 3 | 已完成 |
| V12 | 3 | 已完成 |
| V13 | 3 | 已完成 |
| V14 | 3 | 已完成 |
| V15 | 3 | 已完成 |
| V16 | 3 | 已完成 |
| V17 | 7 | 已完成 |
| V18 | 7（绑定字段暂缓） | 内部变量/类型已完成；绑定字段按设计暂缓 |
| V19 | 7（maxTokens 等绑定字段暂缓） | 内部变量/类型已完成；绑定字段按设计暂缓 |
| V20 | 7 | 已完成 |
| V21 | 1（httpStatus）/7（TokenCipher） | 已完成 |
| V22 | 5 | 已完成 |
| V23 | 5 | 已完成 |
| V24 | 5 | 已完成 |
| V25 | 5 | 已完成 |
| V26 | 5 | 已完成 |
| V27 | 4（领域模型）/5（实体） | 已完成 |
| V28 | 2 | 已完成 |
| V29 | 1 | 已完成 |
| V30 | 1 | 已完成 |
| V31 | 4 | 已完成 |
| V32 | 3/7（按所在文件） | 已完成 |
| V33 | 3/7（按所在文件） | 已完成 |
| V34 | 3/4/7（按对象类型） | 已完成 |
| V35 | 2/3/4/5/6/7（按文件与对象类型） | 已完成 |
| V36 | 4 | 已完成 |
| V37 | 4 | 已完成 |
| V38 | 4 | 已完成 |
| V39 | 4 | 已完成 |
| V40 | 4 | 已完成 |
| V41 | 4 | 已完成 |
| V42 | 3 | 已完成 |
| V43 | 3 | 已完成 |
| V44 | 3 | 已完成 |
| V45 | 3 | 已完成 |
| V46 | 7 | 已完成 |
| V47 | 7 | 已完成 |
| V48 | 7 | 已完成 |
| V49 | 2（Codec）/5（其他存储） | 已完成 |
| V50 | 6 | 已完成 |
| V51 | 6 | 已完成 |
| V52 | 6 | 已完成 |
| V53 | 4 | 主项完成；GiteaClient.file 的 encodedBranchName 留作审查轻微项 |
| V54 | 7 | 已完成 |
| V55 | 5 | 已完成 |
| V56 | 3 | 已完成 |
| V57 | 2（快照测试）/3（runtime 测试） | 已完成 |

## 计划自查与交接

- [x] 83 个清单 ID 均已分配；T07/T19 等删除依赖项和 V18/V19 的配置绑定字段单独列出状态。
- [x] 生产类型仍在原包中，未增加 DTO 层、存储抽象或防御逻辑。
- [x] 快照使用明确旧键编解码，model 不新增 Fastjson2 依赖；账号出口覆盖 Jackson 2，聊天出口覆盖 Jackson 3。
- [x] 五项 Review Focus 均有所属测试；纯局部变量复用原测试，不做反射验证名字的镜像测试。
- [x] 定向 Maven 命令处理上游无指定测试类，并要求目标报告非空；数据库验收不可由跳过代替。
- [x] 原有五处编译不一致已用独立前置提交修复，未记作命名测试红灯。
- [x] Task 1—7 已顺序实施并验证，复选框和 83 项覆盖表已回填。

## 执行记录（2026-12-10）

执行方式：本会话顺序执行（Native）。工作分支：`codex/java-naming-unification`。原工作区及已有运行时简化文档保持原状。

- 已完成：T01—T26、V01—V17、V20—V57 的主项（V53 有一项轻微命名待办），以及 V18/V19 的内部变量、协议类型与响应属性。
- 已被前置工作替代：无；T07、T14、T19 的原有结构仍存在，因此保留结构并落实改名。
- 按设计暂缓：ChatProperties.provider/model/maxIterations/providers、ModelEndpoint.model、SummaryModelProperties.provider/model/maxTokens。旧配置绑定测试通过；未添加可写别名。
- 验证：全量 `clean test`、显式 PostgreSQL 17 集成测试；工具注册/schema、公开 JSON、快照旧键与配置绑定均有契约测试。未调用真实模型、Gitea 或指标平台。
- 前置修复：`ee84412`，仅对齐原有五处编译不一致。七个命名任务与该提交分离。

独立整体审查结果及最终测试计数记录在 [实施结果](2026-12-10-java-naming-unification-results.md)。
