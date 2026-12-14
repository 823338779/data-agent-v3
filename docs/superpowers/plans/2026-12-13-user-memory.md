# 按用户隔离的长期记忆 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 让模型根据当前用户的全部有效标签按需查询跨会话记忆，只有普通聊天能申请逐条确认后的写入。

**Architecture:** PostgreSQL 每条记忆存一行，JSONB 保存标签，版本号保护用户审阅的内容。每次 Agent 执行使用独立的 `memory` 工具，模型调用前刷新标签，工作流只开放查询。普通聊天沿用现有待答断点，在用户确认后将记忆变更和原调用的回执放入同一事务。

**Tech Stack:** Java 17、Spring Boot 4.2.0、Spring AI 2.1.0、MyBatis-Plus、Flyway、PostgreSQL、JUnit Jupiter、React、TypeScript、Vitest、Testing Library。使用仓库现有依赖。

**Spec:** [长期记忆设计](../specs/2026-12-13-user-memory-design.md) · `docs/superpowers/specs/2026-12-13-user-memory-design.md` · `57cd092`。执行前同时阅读设计和本计划。

## Global Constraints

- 账号只取已认证身份。所有目录、检索、单条定位和条件更新都限定 `user_id` 和 `NOT is_deleted`。同一账号跨会话共享记忆。
- 只有普通聊天可以申请写入，所有工作流节点一律只读。显式要求保存、主动识别、仅改标签和删除都须逐条确认。
- `search` 精确匹配任一标签，标签去首尾空白、区分大小写、按首次出现顺序去重。仅省略 `id` 的 `upsert` 可新增，更新提交完整正文和标签集。
- 每次模型调用前列出全部有效标签，不截断、不缓存旧目录，不自动注入正文。不加向量检索、标签表、管理页面或历史回填。
- 按 `AGENTS.md` 编写生产代码和测试。Java 使用显式类型，禁止 `var`，除目标类的 Builder 外只用独立顶层类型。纯数据类型放 `model` 对应领域，数据库实体放 `persistence.entity`。只校验业务边界，保留已有异常处理。

## Review Focus

1. 同一个模型调用 ID 被下一批复用，旧按钮和跨会话答复都不能批准新申请。任务 2、4。
2. 记忆被改动后恢复原文，旧版本仍失效。再次暂停后也要跳过同批针对该 ID 的旧写入。任务 1、5。
3. 用户已确认，回执插入失败时写入回滚。回执提交后模型失败时不重复执行。任务 4、5。
4. 两个账号并发运行，标签可能同名或包含引号、换行。目录必须能按 JSON 还原，工作流恢复时也不能取得写权限。任务 3、7。
5. 刷新页面、连续点击或正文含 Markdown 时，用户始终只能对当前展示的原文提交一次选择。任务 6。

---

## 文件地图与执行约定

任务 1 至 6 分别验证数据、协议、工具、事务、批次和界面，任务 7 完成注册与联调。下列前缀相对仓库根目录，`{A,B}.java` 表示两个独立文件。

| 前缀 | 主目录 | 职责 |
| --- | --- | --- |
| `M/` | `backend/model/src/main/java/com/dataagent/model/` | 记忆类型、待答与运行上下文 |
| `P/` | `backend/persistence/src/main/java/com/dataagent/persistence/` | 数据访问和断点编解码 |
| `T/` | `backend/tool/src/main/java/com/dataagent/tool/` | 参数、描述、查询和变更申请 |
| `R/` | `backend/runtime/src/main/java/com/dataagent/runtime/` | 批次、恢复、模型调用前的钩子 |
| `A/` | `backend/app/src/main/java/com/dataagent/app/` | 聊天受理、事务、Spring 装配 |
| `F/` | `frontend/src/` | 工具状态、确认与答复 |

在 Java 前缀后加 `t` 表示把 `src/main/java` 换成 `src/test/java`，如 `At/` 表示 `backend/app/src/test/java/com/dataagent/app/`。每个任务的 Files 列出完整改动范围。

在仓库根目录用 PowerShell 执行。每个新会话先定义以下 Maven 参数。定向命令中的开关只允许其他模块没有匹配用例，须在输出中核对指定测试类确实执行。

```powershell
$targeted = @('-pl', 'backend/app', '-am', '-Dsurefire.failIfNoSpecifiedTests=false')
$postgres = @('-Dnaming.db.tests=true', '-Dtest=PersistenceNamingIntegrationTest')
```

- 数据库任务沿用 `PersistenceNamingIntegrationTest` 的随机 schema、`createUser()`、`bean(Class<T>)` 和 `jdbc`。使用专用 PostgreSQL 测试库的 `NAMING_TEST_JDBC_URL`、`NAMING_TEST_DB_USER`、`NAMING_TEST_DB_PASSWORD`。缺少连接时记录未验证项，继续可运行的测试。跳过、配置错误与依赖错误都不能当作预期失败或通过。
- 单任务先跑新增测试，确认具体断言失败或新类型尚未定义。实现后重跑同一命令，要求目标用例执行、零失败、零错误、零跳过。前端按 Vitest 输出核对。提交时将本任务实际改动路径放入 PowerShell 数组 `$files`，执行 `git add -- $files`、`git diff --cached --check -- $files`，再按步骤限定路径提交。

### Task 1: 按账号存取记忆与版本

**Files**

- 新增 `backend/persistence/src/main/resources/db/migration/V30__user_memory.sql`。
- 新增 `M/memory/{MemoryItem,MemorySnapshot,MemoryReader}.java`、`P/entity/UserMemoryEntity.java`、`P/mapper/UserMemoryMapper.java`、`P/service/UserMemoryService.java`。
- 扩展 `At/persistence/PersistenceNamingIntegrationTest.java`。

**Interfaces**

- 使用现有 `BaseEntity`、`UuidTypeHandler`、`JsonbTypeHandler` 和 V29 之后的数据库结构。
- 产出 `MemoryItem(UUID id, String content, List<String> tags)`、`MemorySnapshot(MemoryItem item, long version)`。标签用 `List.copyOf` 固定。
- `MemoryReader` 只暴露 `List<String> listTags(UUID userId)`、`List<MemoryItem> search(UUID userId, List<String> tags)`、`Optional<MemorySnapshot> find(UUID userId, UUID id)`。
- `UserMemoryService implements MemoryReader`，另提供 `void insert(UUID userId, MemoryItem item)`、`boolean replace(UUID userId, MemoryItem item, long version)`、`boolean softDelete(UUID userId, UUID id, long version)`。

- [ ] **1.1** 写 `memorySearchIsOwnedAndDistinct`。A 的 x 有金额、展示偏好，y 有展示偏好，B 也有金额。查两个标签应得 `assertEquals(List.of(x, y), hits)`，覆盖 x 较新和同时间 x 的 UUID 较小两种情况。另断言 `assertTrue(service.find(b, x.id()).isEmpty())`、`assertTrue(service.search(a, List.of("未知")).isEmpty())`。
- [ ] **1.2** 写 `memoryChangesRequireOriginalVersion`。先验证 `assertFalse(service.softDelete(b, x.id(), 1))`。A 改标签再改回，断言 `assertEquals(3L, service.find(a, x.id()).orElseThrow().version())`、`assertFalse(service.replace(a, edited, 1))`。删除最后一个引用后断言 `assertTrue(service.find(a, x.id()).isEmpty())`、`assertFalse(service.replace(a, edited, 3))`、`assertFalse(service.listTags(a).contains("金额"))`，B 的标签保持不变。软删除 A 账号后用 `assertDeleted("user_memory", "id", y.id())` 验证级联。
- [ ] **1.3** 运行 `.\mvnw.cmd @targeted @postgres test`，预期缺少记忆类型或表。
- [ ] **1.4** 按设计数据表创建 `user_memory`，校验非空白正文、非空字符串标签数组和删除时间一致性。使用有效行部分索引 `(user_id, updated_at DESC, id)` 和 `maintain_business_record_times()`。基于 V29 重建 `soft_delete_business_children()`，只在账号分支增加记忆软删除与版本递增，保留其他分支。
- [ ] **1.5** 建立三个模型文件和实体。`UserMemoryEntity extends BaseEntity`，映射 `UUID id`、`String content`、`String tagsJson` 对应 `tags`、`long version`。启用 `autoResultMap`，写入版本 1，复用两个字段处理器。
- [ ] **1.6** 在 Mapper 实现 `List<String> listTags(UUID userId)`、`List<UserMemoryEntity> search(UUID userId, List<String> tags)`、`UserMemoryEntity findOwned(UUID userId, UUID id)`。用 `jsonb_array_elements_text`，目录仅取去重标签并排序，检索用 `EXISTS` 与绑定参数匹配，按 `updated_at DESC, id ASC` 排序。自定义查询显式映射 `tags` 到 `tagsJson`。
- [ ] **1.7** Mapper 用 `BaseMapper.insert` 和返回影响行数的 `int replaceOwned(UserMemoryEntity row)`、`int softDeleteOwned(UUID userId, UUID id, long version)`。更新条件包含账号、ID、有效状态和原版本，同一语句执行 `version = version + 1`。服务实现上述接口并转换 JSON 数组，影响零行返回 false。
- [ ] **1.8** 重跑 1.3，要求既有四项和两项新增测试全部通过。
- [ ] **1.9** 提交 `git commit -m "feat: 按账号和版本存取带标签的长期记忆" -- $files`。

### Task 2: 绑定一次确认与一份不可变申请

**Files**

- 新增 `M/memory/MemoryChange.java`。修改 `M/chat/{PendingQuestion,QuestionReply,PendingToolBatch}.java`、`M/tool/AwaitUserInputResult.java`、`P/service/CheckpointJsonCodec.java`。
- 扩展 `Pt/service/PendingToolBatchCodecTest.java`、`At/api/ChatApiNamingContractTest.java`。

**Interfaces**

- 使用 `MemoryItem(UUID id, String content, List<String> tags)`、`MemorySnapshot(MemoryItem item, long version)`。
- 新增 `MemoryChange(String operation, MemorySnapshot before, MemoryItem after)`。内部操作 `create` 只有 after，`update` 两者同 ID，`delete` 只有 before。新 ID 在申请时生成。
- `PendingQuestion` 和 `QuestionReply` 末尾追加可空的 `String confirmationId`。`AwaitUserInputResult`、`PendingToolBatch` 末尾追加可空的 `MemoryChange memoryChange`。保留原有构造签名。
- 记忆问题的 `kind` 为 `memory`，`options=[]`，`allowFreeText=false`。每次只下发一个对应的确认动作和 `cancelMemory`。动作 `confirmMemoryCreate`、`confirmMemoryUpdate`、`confirmMemoryDelete`、`cancelMemory` 分别对应“确认新增”“确认修改”“确认删除”“取消”。

- [ ] **2.1** 写 `memoryPendingRoundTrip`，用新增、修改、删除快照分别验证 `assertEquals(batch, decoded)`、`assertEquals(change, decoded.withOriginSequence(7).memoryChange())`。对错误工具名、错位前缀、缺少快照断言 `assertThrows(IllegalStateException.class, () -> invalid.verifyAgainst(message))`。保留原有 `fixedWireKeysSurviveRenaming` 和 `workflowAnswerUsesLegacyKeys` 的严格键集。
- [ ] **2.2** 写 `memoryReplyIsBoundToOneProposal`。两个问题复用 `call-1`，确认 ID 不同，断言 `assertTrue(first.accepts(reply, "确认修改"))`、`assertFalse(second.accepts(reply, "确认修改"))`、`assertFalse(first.accepts(new QuestionReply("call-1", null), "确认"))`。断言 `assertFalse(first.accepts(wrongAction, "确认删除"))` 和 `assertFalse(ask.accepts(reply, "确认"))`。公开问题 JSON 只比旧键集多 `confirmationId`。
- [ ] **2.3** 运行 `.\mvnw.cmd @targeted "-Dtest=PendingToolBatchCodecTest,ChatApiNamingContractTest" test`，预期缺少快照或新构造签名。
- [ ] **2.4** 实现上述记录与兼容构造器，新增的公开字段单独使用 `@JsonInclude(JsonInclude.Include.NON_NULL)`。在 `PendingQuestion.accepts(QuestionReply reply, String answer)` 对记忆要求调用 ID、非空确认 ID、允许动作匹配。其他问题拒绝携带记忆确认 ID 的答复。保留工作流的 `PendingQuestion.verifyAgainst`。
- [ ] **2.5** `PendingToolBatch.verifyAgainst(AssistantMessage batch)` 保留已完成前缀和调用位置校验，仅当记忆问题、快照和原 `memory` 调用同时存在时允许该分支。其余仍匹配 `ask_user`。`withOriginSequence(int sequence)` 保留快照。
- [ ] **2.6** 在 `CheckpointJsonCodec` 的批次、问题、答复编解码中仅在存在值时写入 `memoryChange`、`confirmationId`。还原为具名记录，旧断点缺字段按 null 处理。快照不放进公开问题。
- [ ] **2.7** 重跑 2.3，确认两类新断言和既有协议测试全部通过。
- [ ] **2.8** 提交 `git commit -m "feat: 将记忆变更快照绑定到一次待答确认" -- $files`。

### Task 3: 工具查询、动态描述与变更预览

**Files**

- 新增 `M/memory/{MemoryArguments,MemorySearchResponse}.java`、`T/memory/MemoryTool.java`。
- 新增 `Tt/memory/{MemoryToolTest,StubMemoryReader}.java`，暂不注册 Spring Bean。

**Interfaces**

- 使用 `MemoryReader.listTags(UUID)`、`search(UUID, List<String>)`、`find(UUID, UUID)` 和 `AwaitUserInputResult(PendingQuestion pendingQuestion, MemoryChange memoryChange)`。
- 产出 `MemoryArguments(String action, UUID id, String content, List<String> tags)`、`MemorySearchResponse(List<MemoryItem> items)`。
- `MemoryTool implements BatchControlTool`，构造器 `MemoryTool(MemoryReader reader)`，`NAME = "memory"`。提供 `void bind(UUID userId, boolean inWorkflow)`、`void refreshTags()`、`ToolDefinition getToolDefinition()`、`ToolExecutionResult execute(ToolCall call)`、`static MemoryArguments parse(String input)`。

- [ ] **3.1** 用独立的 `StubMemoryReader` 记录查询参数。写 `searchUsesOnlyBoundAccount`，输入 `[" SQL ","SQL","sql"]`，断言 `assertEquals(List.of("SQL","sql"), reader.tags)`、`assertEquals(owner, reader.userId)` 和 `assertEquals(Set.of("id","content","tags"), itemKeys)`。用 `assertThrows(IllegalArgumentException.class, () -> MemoryTool.parse(input))` 覆盖显式 `id:null`、空 ID、非法 UUID、空白正文、空数组、空标签、非字符串标签、缺字段、伪造 userId 或 confirmed。
- [ ] **3.2** 写 `proposesExactlyOneChange`。空目录时断言 `assertTrue(description.contains("[]"))`。省略 ID 新增，断言 `assertNotNull(change.after().id())`。用设计中的金额示例和纯标签修改验证 `assertEquals(old, change.before())`、`assertEquals(updated, change.after())`，断言 `assertTrue(preview.contains("金额默认以亿元展示"))`，同时核对 ID、原文、旧标签和新标签。删除断言 `assertNull(change.after())`。不存在、已删除或他人 ID 都让查询返回空，修改和删除都断言 `assertEquals("记忆不存在", failure.getMessage())`。
- [ ] **3.3** 写 `workflowCannotProposeChanges`。断言 `assertEquals(List.of("search"), actions)`、`assertFalse(description.contains("upsert"))`，直接传两种写操作均得 `assertEquals("工作流只能查询长期记忆", failure.getMessage())`。普通聊天的动作集合为 `Set.of("search","upsert","delete")`。
- [ ] **3.4** 运行 `.\mvnw.cmd @targeted "-Dtest=MemoryToolTest,ToolSchemaContractTest" test`，预期找不到 `MemoryTool`。
- [ ] **3.5** 实现两个记录和 `parse`。按设计的字段集合逐分支声明输入 Schema，拒绝额外字段。用 Jackson 3 的树节点先区分缺少 `id` 与显式 null，再解析 UUID。字符串标签逐项 `strip()` 后保序去重。未知标签仍交给查询，不按已有标签限制新增。
- [ ] **3.6** 实现 `bind`、`refreshTags` 和 `getToolDefinition`。首次绑定前可读工具名。用 `JsonMapper.writeValueAsString` 编码标签。每次用设计“模型看到的动态描述”中的原文和 JSON 序列化的完整标签数组重建描述，工作流只保留查询说明及“当前工作流只允许查询”。读取异常直接传播。
- [ ] **3.7** 实现 `execute`。先检查执行范围，查询只返回 `ToolReceiptResult` 中的 `items`。写申请读取本人有效记录，生成任务 2 的快照和每次独立的 `UUID.randomUUID().toString()` 确认 ID。按设计示例展示完整原文和标签，返回待答结果。所有写方法都留在工具依赖之外。
- [ ] **3.8** 重跑 3.4，要求工具测试与既有 Schema 契约通过。
- [ ] **3.9** 提交 `git commit -m "feat: 提供按标签查询和逐条确认的记忆工具" -- $files`。

### Task 4: 领取答复并原子提交记忆与回执

**Files**

- 新增 `M/memory/MemoryWriteResponse.java`。修改 `R/persistence/ConversationStore.java`、`A/PostgresConversationStore.java`、`Rt/agent/RecordingConversationStore.java`。
- 扩展 `At/persistence/PersistenceNamingIntegrationTest.java`，沿用该类已有的普通聊天快照构造方式。

**Interfaces**

- 使用 `UserMemoryService.insert(UUID, MemoryItem)`、`replace(UUID, MemoryItem, long)`、`softDelete(UUID, UUID, long)` 及服务器领取的 `PendingToolBatch`、`UserAnswer`。
- 新增 `MemoryWriteResponse(String status, UUID id)`。在 `ConversationStore` 及其两个实现增加 `ToolResultPart resolveMemory(AccountIdentity identity, String runId, int messageSequence, int modelIteration, PendingToolBatch pending, UserAnswer answer)`。它已保存公开回执，返回不带跨 Run 定位属性的模型回执。

- [ ] **4.1** 写 `memoryApprovalIsSingleUse`。r1 保存待答快照，r2 经 `begin` 领取。对其他账号的会话、本人其他会话、旧 ID、无按钮动作及完成后重放断言 `assertThrows(StaleQuestionReplyException.class, () -> store.begin(actor, session, message, invalidReply))`。执行前 `assertTrue(service.find(owner, id).isEmpty())`，执行后 `assertEquals("created", response.status())`，清除原会话后 `assertTrue(service.find(owner, id).isPresent())`。
- [ ] **4.2** 写 `memoryReceiptsReflectDecision`。分别提交编辑、删除、取消及过期版本，断言 `assertEquals(List.of("updated","deleted","cancelled","conflict"), statuses)`。取消和冲突前后数据一致。在编辑用例中让写入后的运行以 FAILED 结束，另一会话仍可查到修改。检查公开回执的 `assertEquals(originRun, saved.attributes().get(ConversationTranscript.TOOL_ORIGIN_RUN))` 与原序号，原调用仅有一个回执。
- [ ] **4.3** 写 `receiptFailureRollsBackMemory`。在 r2 先用 `appendAssistant` 占用序号 1，再用同一序号提交，断言 `assertThrows(DataAccessException.class, () -> store.resolveMemory(identity, r2, 1, 0, batch, answer))` 和 `assertTrue(service.find(owner, id).isEmpty())`。结束失败运行后验证旧断点不再待答，备用回执没有“确认新增”或 `created`。
- [ ] **4.4** 运行 `.\mvnw.cmd @targeted @postgres test`，预期缺少 `resolveMemory`。
- [ ] **4.5** 增加上述接口、响应记录与测试替身。替身用 `List<MemoryChange> decisions` 记录提交，允许脚本指定返回的 `ToolResultPart`，沿用 `writes` 记录一次序号和原调用来源。
- [ ] **4.6** 在 `PostgresConversationStore.begin` 的普通聊天分支沿用账号、会话锁和 `accepts` 领取。调整 `closeClaimedQuestion(CheckpointState state, String answer)`，已完成前缀原样保留，当次记忆确认和未执行的后续调用只写“执行结果未确认，不自动重试”。不改变普通提问的答复和工作流领取。
- [ ] **4.7** 在 `PostgresConversationStore.resolveMemory` 上使用 `@Transactional`，先锁定当前账号的活动 Run。校验 `pending.pendingQuestion().accepts(answer.questionReply(), answer.answerText())`，只使用已领取的快照。取消返回 `cancelled` 并标记 `TOOL_SKIPPED`，确认按快照操作调用存储服务，成功返回 `created`、`updated` 或 `deleted`。影响零行返回 `conflict`，`isError=true` 并在回执属性 `memory.conflictId` 保存目标 UUID 字符串。
- [ ] **4.8** 在同一事务中调用现有 `appendToolResult`，对保存的副本合并 `TOOL_ORIGIN_RUN`，使用原助手消息序号、原调用 ID 和当前 Run 消息序号。写入异常向外传播，事务一起回滚。
- [ ] **4.9** 重跑 4.4，检查三项新增数据库用例与已有用例均执行并通过。
- [ ] **4.10** 提交 `git commit -m "feat: 在一个事务内保存记忆变更与跨轮回执" -- $files`。

### Task 5: 暂停批次、逐条恢复并隔离冲突

**Files**

- 修改 `R/agent/{RunExecution,ChatRuntime}.java`、`R/toolexecutor/ToolBatchExecutor.java`。
- 新增 `Rt/agent/{MemoryBatchTest,FixedMemoryReader}.java`。沿用同包的 `ScriptedChatModel`、`RecordingConversationStore` 和 `ChatRuntimeTest` 的启动方式。

**Interfaces**

- 使用 `MemoryTool.bind(UUID, boolean)`、`MemoryTool.parse(String)`、`ConversationStore.resolveMemory(AccountIdentity, String, int, int, PendingToolBatch, UserAnswer)`。
- 新增 `RunExecution.inWorkflow(): boolean`、`ToolResultPart RunExecution.resolveMemory(PendingToolBatch pending, UserAnswer answer)`。保留 `ToolBatchExecutor.resume(ToolCallingChatOptions options)` 入口。

- [ ] **5.1** 写 `pausesTwiceWithoutReplayingPrefix`。脚本依次请求查询、修改、删除。首次暂停断言 `assertTrue(store.decisions.isEmpty())`、`assertFalse(store.answer.getText().contains("是否修改"))`。确认修改后断言 `assertEquals(1, store.decisions.size())`、`assertNotEquals(first.confirmationId(), second.confirmationId())`。取消删除后检查 `assertEquals(1, reader.searchCount)` 和 `assertEquals(List.of("search","edit","delete"), receiptIds)`，三条回执按调用 ID 各出现一次。
- [ ] **5.2** 写 `conflictSurvivesAnotherPause`。依次安排修改 X 冲突、修改 Y 待答、删除 X、查询。恢复 Y 后断言 `assertEquals("true", skipped.attributes().get(ConversationTranscript.TOOL_SKIPPED))`、`assertEquals(1, reader.searchCount)`、`assertNull(store.checkpoint.executionState().pendingQuestion())`。新批次可重新查询并申请修改 X。
- [ ] **5.3** 写 `checksScopeBeforeResolving`，分别移除末位待答的 memory 和批次尾部工具，断言 `assertEquals(ConversationRunStatus.FAILED, store.status)`、`assertTrue(store.decisions.isEmpty())`。写 `modelFailureDoesNotRepeatDecision`，提交后脚本抛错，断言 `assertEquals(1, store.decisions.size())`，没有第二条同源回执。
- [ ] **5.4** 运行 `.\mvnw.cmd @targeted "-Dtest=MemoryBatchTest,ChatRuntimeTest" test`。新测试先用每次创建并绑定的真实工具，预期暂停时丢快照或恢复时只得到按钮文字。
- [ ] **5.5** 在 `RunExecution` 公开现有工作流标志的只读访问器。实现 `resolveMemory`，在现有中断保护内提交，成功后 `nextSequence` 只加一次。`ChatRuntime.visibleReply(AgentState state)` 对记忆待答返回 `new AssistantMessage(reply.getText())`，不重复原始工具调用，问题单独由终态事件携带。
- [ ] **5.6** `ToolBatchExecutor.executeRemaining` 把 `waiting.memoryChange()` 保存进断点。恢复时先验证原批次、允许范围与当前范围的交集，包含记忆调用本身和所有尾部工具。拒绝工作流写入。用 `MemoryTool.parse` 核对原始操作、目标、正文和标签与快照一致，新增必须原本省略 ID。仅从断点取执行内容。
- [ ] **5.7** `resume` 对记忆只调用一次 `run.resolveMemory`，将结果加入前缀，不再调用 `appendTool` 或把按钮文字当回执。保持普通提问、旧快照和工作流交接分支原样。
- [ ] **5.8** `executeRemaining` 从批次前缀的 `memory.conflictId` 恢复冲突集合。仅对同 ID 的后续修改和删除合成带 `TOOL_SKIPPED` 的“记忆已变化，请重新查询后再申请”回执。参数非法仍走原有工具错误路径。新批次从空集合开始。
- [ ] **5.9** 重跑 5.4，确认新用例和原有暂停、交接、摘要恢复行为通过。
- [ ] **5.10** 提交 `git commit -m "feat: 逐条恢复记忆确认并跳过同批过期写入" -- $files`。

### Task 6: 普通聊天展示确认内容并发送选择

**Files**

- 修改 `F/types.ts`、`F/App.tsx`、`F/styles.css`。新增 `F/App.memory.test.tsx`。

**Interfaces**

- 使用任务 2 的公开问题和动作。现有 `POST /api/chat/stream` 继续接收 `{sessionId, message, feedback}`。
- `type PendingAction = WorkflowAction | 'confirmMemoryCreate' | 'confirmMemoryUpdate' | 'confirmMemoryDelete' | 'cancelMemory'`。扩展 `PendingQuestion.kind`、`confirmationId?: string`、`actions?: PendingAction[]`。更新 `send(event?: FormEvent, option?: string, action?: PendingAction): Promise<void>`。

- [ ] **6.1** 写 `rendersMemoryExactlyOnce`。用 Testing Library 渲染 App，替换配置、会话列表、历史和流式响应。用 SSE 完成事件及刷新后的历史各测一次，正文包含换行、`**金额**` 和 HTML 字样。断言 `expect(group.textContent).toContain(question)`、`expect(group.querySelector("strong")).toBeNull()`、`expect(screen.getAllByRole("group", {name: question})).toHaveLength(1)`，`expect(screen.getByRole("textbox").hasAttribute("disabled")).toBe(true)`。
- [ ] **6.2** 写 `sendsOnlyCurrentDecision`，覆盖四个按钮与双击。断言 `expect(posts).toHaveLength(1)`、`expect(body.message).toBe("确认修改")`、`expect(body.feedback).toEqual({toolCallId:"m1",confirmationId:"p1",action:"confirmMemoryUpdate"})`。模拟 409 后重载历史，禁止自动重发，原工作流断言 `expect(workflowBody.feedback).toEqual({toolCallId:"w1",action:"commit"})`。
- [ ] **6.3** 写 `showsMemoryConflict`，断言 `expect(screen.getByText("记忆已变化，请重新查询后再申请")).toBeTruthy()`。取消后的卡片断言 `expect(screen.getByText("未执行")).toBeTruthy()`。
- [ ] **6.4** 运行 `npm.cmd --prefix frontend test -- --run src/App.memory.test.tsx`，预期已完成消息不显示问题或缺少确认 ID。
- [ ] **6.5** 更新类型和 `actionLabels`。记忆问题始终从 `pendingQuestion.question` 以 React 文本节点展示在按钮旁，独立样式保留换行与长文本折行。仅记忆动作带确认 ID，不允许自由文本。沿用已有请求互斥和提交后刷新历史。
- [ ] **6.6** 调整 `ToolCall` 的记忆状态文案。待答时显示“等待确认”，取消沿用“未执行”，memory 返回 `status=conflict` 时显示 6.3 的提示。其他工具格式保持不变。
- [ ] **6.7** 重跑 6.4，执行 `npm.cmd --prefix frontend run build`，要求组件测试通过，TypeScript 与 Vite 构建均成功。
- [ ] **6.8** 提交 `git commit -m "feat: 在普通聊天中展示并确认单条长期记忆变更" -- $files`。

### Task 7: 装配独立工具，验证全链路与工作流只读

**Files**

- 新增 `R/prompt/MemoryContext.java`、`A/config/MemoryConfiguration.java`。修改 `M/agent/AgentRunContext.java`、`R/agent/ReactAgent.java`。
- 调整构造参数 `Rt/prompt/{AgentPromptTest,ConversationSummarizerTest}.java`、`At/sandbox/SandboxServiceTest.java`。
- 新增 `At/config/{MemoryToolScopeTest,CatalogMemoryReader}.java`。扩展 `Rt/agent/MemoryBatchTest.java`、`At/persistence/PersistenceNamingIntegrationTest.java`。

**Interfaces**

- 使用 `RunExecution.inWorkflow()`、`MemoryTool(MemoryReader reader)`、`void bind(UUID userId, boolean inWorkflow)`、`void refreshTags()`。
- `AgentRunContext` 构造参数末尾追加 `boolean inWorkflow`。`MemoryContext implements Hook` 提供 `void beforeAgent(AgentRunContext context)`、`void beforeModel(AgentRunContext context, ToolCallingChatOptions options)`。`MemoryConfiguration` 提供 `MemoryTool memoryTool(MemoryReader reader)` 和 `MemoryContext memoryContext()`。

- [ ] **7.1** 参照 `KnowledgeToolScopeTest` 写 `catalogIsScopedAndRefreshed`。关闭知识库，在同一个 Agent 并发运行两账号。在模型拦截器中立即复制描述字符串，避免后续刷新改变观测值，断言 `assertNotSame(firstTool, secondTool)`、`assertEquals(expectedTags, decodedTags)`、`assertFalse(description.contains(otherPrivateTag))`。目录含共用标签、引号、换行和多字节字符。相邻两次模型请求之间替换目录，断言 `assertEquals(List.of(oldTags,newTags), captured)`，系统消息中没有标签或正文。
- [ ] **7.2** 写 `catalogFailureIsNotAnEmptyAccount`，断言 `assertThrows(IllegalStateException.class, () -> agent.run(run, state, "金额", null))`，目录失败时 `assertEquals(0, modelCalls.get())`。排除该工具时断言 `assertEquals(0, reader.catalogCalls)`。真实空目录单独检查 `assertTrue(description.contains("[]"))`。
- [ ] **7.3** 在 `MemoryBatchTest` 用真实钩子替换手工绑定。写 `allNodesStayReadOnlyAfterResume`，通过 `WorkflowRunner` 启动、在 `ask_user` 处暂停恢复、经过禁用提问的开发节点、结束后再开普通聊天。断言 `assertEquals(List.of("search"), workflowActions)`、`assertTrue(store.decisions.isEmpty())`，强行写入只得“工作流只能查询长期记忆”，回到普通聊天恢复三个操作。
- [ ] **7.4** 写数据库用例 `approvedTagsAreVisibleOnNextModelCall`。使用真正的 Spring 工具、`PostgresConversationStore` 及只返回本地响应的 `ModelInterceptor`。四次请求依次为申请、从数据库恢复并取消、用户再次明确申请、恢复并确认。断言 `assertEquals(List.of(List.of(), List.of(), List.of(), List.of("金额")), catalogs)`。在另一会话查询，断言 `assertEquals(createdId, hits.get(0).id())`。
- [ ] **7.5** 运行 `.\mvnw.cmd @targeted "-Dtest=MemoryToolScopeTest,MemoryBatchTest,KnowledgeToolScopeTest" test`，预期缺少记忆装配或工作流标志。
- [ ] **7.6** 将 `run.inWorkflow()` 传入 `AgentRunContext`，现有三处普通测试传 false。在 `MemoryContextHook` 使用 `@Order(-100)`，早于 `ConversationSummarizerHook` 的 0。只取当前 `context.tools()` 中的实例，执行前绑定身份和场景，每次调用模型前刷新目录。
- [ ] **7.7** 在独立的 `MemoryConfiguration` 注册 prototype 工具和无状态钩子，沿用 `ChatConfiguration` 的 `ObjectProvider<ToolCallback>`。不依赖 `app.rag.enabled`，不按节点名推测权限。
- [ ] **7.8** 重跑 7.5 和 `.\mvnw.cmd @targeted @postgres test`，核对三个定向类及所有数据库场景实际通过。
- [ ] **7.9** 运行 `.\mvnw.cmd -pl backend/app -am "-Dnaming.db.tests=true" test`、`npm.cmd --prefix frontend test -- --run`、`npm.cmd --prefix frontend run build`。后端应显示 `BUILD SUCCESS`，数据库用例不跳过，前端全绿。没有测试库时另跑不带数据库开关的回归，单列未验证项。
- [ ] **7.10** 提交 `git commit -m "feat: 按模型调用刷新用户标签并限制工作流只读" -- $files`。
- [ ] **7.11** 用 `git status --short` 和 `git diff --check 57cd092..HEAD` 核对交付范围与空白错误。
