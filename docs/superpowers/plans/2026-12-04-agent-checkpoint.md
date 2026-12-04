# Agent 完整状态 Checkpoint Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [x]`) syntax for tracking.

**Goal:** 一次 Agent 调用成功后原子保存完整状态，后续调用通过最新 checkpoint 恢复消息与业务状态。

**Architecture:** `OverAllState` 导出和还原完整 Map，`CheckpointSaver` 管理单条 JSONB 状态快照。`PostgresSaver` 协调最终回答、checkpoint 和 Run 终态事务，`ReactAgent` 在最终成功分支提交状态。恢复来源为最新 checkpoint，空结果对应空状态。

**Tech Stack:** Java 17 源码兼容，Spring Boot 4.2.0，Spring AI 2.1.0，MyBatis-Plus，PostgreSQL，Flyway，Jackson 3 的 `tools.jackson` API，JUnit 5 与 Testcontainers。

**Spec:** [已批准设计](/E:/IdeaProjects/agent-root/runtime-impl/docs/superpowers/specs/2026-12-04-agent-checkpoint-design.md)

## Global Constraints

- 一次 Agent 调用成功产生最终回答后保存一份 checkpoint。
- 新调用读取最新 checkpoint，恢复状态，再合并当前输入。
- 采用完整状态快照方案，消息和业务状态统一序列化到 checkpoint 的 `state_data`。
- 切换时旧会话及 checkpoint 数据将全部清空，直接使用统一的完整状态格式。
- 复用自增 bigint checkpoint ID 和当前 PostgreSQL 存储。
- 业务状态使用 JSON 数据类型，消息复用 SessionEventCodec。
- 当前系统指令随工作消息保存和恢复的行为纳入设计。
- 运行控制使用现有 ReAct 循环，首版接口服务最新 checkpoint 的恢复。
- 遵循根目录 AGENTS.md 的直白业务表达和最小改动要求。此次改动覆盖的旧格式解析、消息区间写入和历史补齐代码随调用者迁移一起移除。

## Review Focus

- 可变的嵌套 Map、List 和消息元数据应与导出的状态副本隔离，业务空值可往返，任务 1 覆盖。
- JSON 数值及消息 parts、metadata、工具错误标志应按明示类型契约恢复，任务 2 覆盖。
- 首次成功之前已有失败工具历史时，新提问从空状态加当前输入开始，任务 2 覆盖。
- 最终回答已经进入状态后数据库保存失败，原始回答、checkpoint 和成功终态一起回滚，任务 2 覆盖。
- 同会话重复受理、不同会话隔离和重启留下活动 Run 时，各会话恢复已提交状态，任务 2 覆盖。

## 文件与实施边界

仓库根目录为 `E:/IdeaProjects/agent-root/runtime-impl`。以下路径相对此根目录。当前工作区已有未提交的 checkpoint 相关修改及 V8 迁移，执行时以当前完整工作区为基线，先记录已有 diff，隔离工作区须带入这部分输入。

| 任务 | 文件 | 职责 |
| --- | --- | --- |
| 1 新建 | `backend/model/src/main/java/com/metricplatform/runtimeimpl/persistence/Checkpoint.java` | 已存储快照的数据对象 |
| 1 新建 | `backend/agent-runtime/src/main/java/com/metricplatform/runtimeimpl/persistence/CheckpointSaver.java` | 状态快照读写契约 |
| 1 修改 | `backend/agent-runtime/src/main/java/com/metricplatform/runtimeimpl/agent/OverAllState.java` | 完整状态还原和导出 |
| 1 必要时修改 | `backend/agent-runtime/src/main/java/com/metricplatform/runtimeimpl/helper/ConversationTranscript.java` | 复用消息复制，补齐实际测试要求的嵌套复制 |
| 1 测试 | `backend/app/src/test/java/com/metricplatform/runtimeimpl/agent/OverAllStateTest.java` | 状态、消息归并和副本隔离 |
| 2 修改 | `backend/model/src/main/java/com/metricplatform/runtimeimpl/persistence/RunStartContext.java` | 携带恢复状态 |
| 2 修改 | `backend/agent-runtime/src/main/java/com/metricplatform/runtimeimpl/persistence/Saver.java` | 完成事务接收最终完整状态 |
| 2 修改 | `backend/agent-runtime/src/main/java/com/metricplatform/runtimeimpl/agent/ReactAgent.java` | 还原状态、归并提问与最终回答 |
| 2 修改 | `backend/persistence/src/main/java/com/metricplatform/runtimeimpl/persistence/PostgresSaver.java` | 新恢复入口与最终提交事务 |
| 2 修改 | `backend/persistence/src/main/java/com/metricplatform/runtimeimpl/persistence/service/ChatCheckpointService.java` | 实现 CheckpointSaver 与状态编码 |
| 2 修改 | `backend/persistence/src/main/java/com/metricplatform/runtimeimpl/persistence/mapper/ChatCheckpointMapper.java` | 简化后的 checkpoint 数据访问 |
| 2 修改 | `backend/persistence/src/main/java/com/metricplatform/runtimeimpl/persistence/entity/ChatCheckpointEntity.java` | 五字段表结构映射 |
| 2 新建 | `backend/persistence/src/main/resources/db/migration/V9__agent_state_checkpoint.sql` | 清理消息区间结构，完整 state_data 非空 |
| 2 修改 | `backend/persistence/src/main/java/com/metricplatform/runtimeimpl/persistence/service/HistoryMessageService.java` | 保留历史写入与整会话读取，移除游标入口 |
| 2 修改 | `backend/agent-runtime/src/main/java/com/metricplatform/runtimeimpl/helper/ConversationTranscript.java` | 删除失去调用者的历史回放方法，保留展示配对能力 |
| 2 测试 | `backend/app/src/test/java/com/metricplatform/runtimeimpl/persistence/PostgresSaverIT.java` | 数据库、运行恢复、失败与迁移 |
| 2 测试 | `backend/app/src/test/java/com/metricplatform/runtimeimpl/config/ChatSummarizationTest.java` | Hook 状态及最终提交参数 |
| 2 测试 | `backend/app/src/test/java/com/metricplatform/runtimeimpl/config/ChatToolIntegrationTest.java` | 工具主流程与输入契约 |

本计划包含两个有独立验证结果的实现任务。存储表与完成接口存在直接依赖，在任务 2 中一起切换。数据库测试使用临时 PostgreSQL 容器。应用数据库的实际切换以批准设计中的旧数据清空前提执行。

## Task 1 完整状态边界

**Interfaces**

- Consumes `ConversationTranscript.copyMessages(List<Message>)` 与现有 `OverAllState.updateState(Map<String, Object>)` 归并语义。
- Produces `Checkpoint(long checkpointId, String sessionId, String runId, Map<String, Object> state, Instant createdAt)` 数据 record，访问器采用 record 命名。
- Produces `CheckpointSaver.getLatest(String sessionId) -> Optional<Checkpoint>`。
- Produces `CheckpointSaver.put(String sessionId, String runId, Map<String, Object> state) -> Checkpoint`。
- Produces `OverAllState(Map<String, Object> state)` 构造器与 `public Map<String, Object> data()`，现有 List 构造器继续服务既有调用者。

- [x] **1. 为完整状态增加失败测试。** 在 `OverAllStateTest` 添加 `restoresAndExportsCompleteState`，业务状态包含 `checkedRound=2`、嵌套对象以及 messages，空 Map 恢复为空消息。主要断言为下面的代码。

```java
OverAllState restored = new OverAllState(source);
assertThat(restored.messages()).containsExactly(question, answer);
assertThat(restored.value("checkedRound", Integer.class)).contains(2);
assertThat(restored.data()).containsEntry("checkedRound", 2);
assertThat(new OverAllState(Map.of()).messages()).isEmpty();
```

- [x] **2. 增加副本隔离与归并测试。** 添加 `detachesNestedStateAndMessageMetadata`，传入可变嵌套 Map、List、业务空值及嵌套消息 metadata，导出后修改输入集合、原始消息元数据及工作状态，断言导出值保持原值。恢复出的另一个状态追加新消息，断言原快照消息数量保持原值。延续现有同 messageId 更新与匿名消息顺序测试。
- [x] **3. 验证测试失败。** 执行 `mvn -pl backend/app -am '-Dtest=OverAllStateTest' '-Dsurefire.failIfNoSpecifiedTests=false' test`，预期由于缺少完整状态构造器或 `data()` 失败，记录实际原因。
- [x] **4. 实现完整状态导出与还原。** 在 `OverAllState` 中用保留键 `messages` 组合消息与其他 values。还原和导出分别建立独立的消息与 JSON 集合副本。JSON 的嵌套 Map/List 按结构复制，使用能够容纳 null 的集合。消息复制复用 `copyMessages`，仅在测试证明存在嵌套别名时补齐该逻辑。按现有归并策略处理 `updateState`。
- [x] **5. 新建 Checkpoint 和 CheckpointSaver。** 按 Interfaces 的类型与签名创建。Checkpoint 仅承载存储结果，JSON 编码归持久化模块负责。
- [x] **6. 运行状态回归。** 执行 `mvn -pl backend/app -am '-Dtest=OverAllStateTest,SummarizationHookTest' '-Dsurefire.failIfNoSpecifiedTests=false' test`。预期全部通过，既有摘要和消息归并断言通过。
- [x] **7. 提交本任务改动。** 用 `git diff --check` 检查后提交本任务文件与测试，提交说明为 `refactor: expose complete agent checkpoint state`。

## Task 2 持久化与 Agent 主调用链切换

**Interfaces**

- Consumes 任务 1 的 Checkpoint、CheckpointSaver、OverAllState 完整状态接口。
- Produces `RunStartContext(String runId, Map<String, Object> state, boolean checkpointRestored)`，沿用现有 Lombok 风格，读取方法为 `getState()`。
- Produces `Saver.finishCompleted(String runId, int sequence, int modelIteration, Map<String, Object> state, AssistantMessage answer)`，state 中已经包含最终回答。
- Produces `ChatCheckpointService implements CheckpointSaver`，实现任务 1 的两个方法。
- Preserves `Saver.begin(String sessionId, UserMessage question)` 和聊天 HTTP/SSE 入口。

### 编码与数据库决定

业务值使用 JSON 类型。整数按 Jackson 默认无类型读取规则恢复为 Integer、Long 或 BigInteger，分别容纳 int 范围、long 范围和更大的整数。有限浮点数恢复为 Double。小整数以 Long 传入时，JSON 往返后可规范化为 Integer。Map/List 及 null 保留 JSON 语义。消息自身通过 `SessionEventCodec` 编解码。

`state_data` 根对象直接保存状态键。写入时复制 state，把 messages 替换为 `SessionEventCodec.EncodedEvent` 列表后序列化。读取时还原根 Map，逐条将 messages 条目转成 EncodedEvent，再调用 codec 还原 Message。根 Map 的原始输入及消息内容在编码期间保持独立。

V8 的检查约束预期为 PostgreSQL 生成的 `chat_checkpoint_check`，实施时在临时数据库验证名称。V9 依次删除该约束、`start_message_id`、`end_message_id`、`history_seq`，删除 `chat_model_message`，将 `state_data` 改为 NOT NULL，并更新列注释。数据库主键、会话和 Run 外键、最新 checkpoint 索引继续服务新结构。

- [x] **1. 运行当前数据库测试取得基线。** 执行 `mvn -pl backend/app -am '-Dtest=PostgresSaverIT' '-Dsurefire.failIfNoSpecifiedTests=false' test`，记录当前结果。测试环境使用已有 PostgreSQL 16 Alpine Testcontainers 配置。
- [x] **2. 将现有测试调用切换到完整状态契约。** 修改三个调用方测试文件中的 `RunStartContext` 构造和 `finishCompleted` 参数，传入的 state.messages 包含一次最终回答。将原有 parts、摘要重启、工具多轮和回滚断言迁移到 `CheckpointSaver.getLatest(sessionId).orElseThrow().state()`，对数据库断言使用 checkpoint 数量、run_id 和完整状态字段。
- [x] **3. 增加持久化契约测试 `roundTripsCompleteStateAndSelectsLatestCheckpoint`。** 在 PostgresSaverIT 内通过两个连续成功调用保存不同业务状态，断言 checkpointId 递增、session/run 关联正确、createdAt 非空，并从 getLatest 读取第二份状态。编码用例涵盖 `2`、`3_000_000_000L`、超 long 的 BigInteger、`1.25d`、业务 null、嵌套列表和消息 parts/metadata。

```java
assertThat(latest.checkpointId()).isGreaterThan(previous.checkpointId());
assertThat(latest.state()).containsEntry("checkedRound", 2);
assertThat(latest.state().get("large")).isEqualTo(3_000_000_000L);
assertThat(latest.state().get("ratio")).isEqualTo(1.25d);
assertThat(latest.state()).containsEntry("optional", null);
```

- [x] **4. 覆盖恢复边界。** 将现有部分工具历史续问测试调整为 `restoresOnlyTheLastCompletedStateAfterIncompleteRun`。A 成功后，B 写入工具请求、成功回执和部分输出再失败或取消，C 恢复的 messages 与业务值必须等于 A 的快照。历史查询仍包含 B 的工具回执和部分正文。增加 `startsEmptyWhenOnlyIncompleteHistoryExists`，首轮中断后的 begin 返回空 state，Agent 实际模型输入仅含系统指令和当前提问。覆盖 FAILED、CANCELLED、ITERATION_LIMIT，以及重启生成的 INTERRUPTED 状态。
- [x] **5. 覆盖边界提交与重启 Hook。** 延续每次模型调用前记录 checkpoint 数量的测试，预期结束前数量为 0，成功后为 1。捕获 `finishCompleted` 的 state，断言最终回答恰好一次。通过应用关闭再启动，验证首个 Hook 读取之前保存的业务键，模型轮次为 1，系统消息和摘要顺序正确。
- [x] **6. 保留并更新事务回滚测试。** 使用现有临时 CHECK 约束让 checkpoint 写入失败，断言新最终回答未落历史、当前 Run 仍为 RUNNING、checkpoint 数量保持原值。移除测试约束后直接重试同一活动 Run 的 `finishCompleted` 并验证成功。另通过 Agent 正常入口覆盖提交失败后的 FAILED 收尾和上一份快照可继续读取。
- [x] **7. 调整结构与隔离测试。** 将旧区间、旧 JSON 和历史迁移测试替换为 `createsOnlyTheCompleteCheckpointSchema` 与 `keepsSessionsIsolatedAndClearsConversation`。空数据库完整执行迁移后，断言 checkpoint 仅有五个设计字段、state_data 非空约束存在、消息窗口表已移除。两个会话各自恢复自己的状态，同会话第二个活动 begin 抛 ActiveConversationRunException，清空已结束会话后 checkpoint 和原始历史均为空。
- [x] **8. 运行失败验证。** 执行 `mvn -pl backend/app -am '-Dtest=PostgresSaverIT,ChatSummarizationTest,ChatToolIntegrationTest' '-Dsurefire.failIfNoSpecifiedTests=false' test`，预期新 Map 参数、完整状态恢复或新结构断言失败，确认原因来自待实现的契约。
- [x] **9. 修改调用数据契约。** 更新 RunStartContext 和 Saver 为 Interfaces 的定义，移除消息首尾 ID 保存接口，依次修正调用者以通过编译。
- [x] **10. 实现 checkpoint 存储和迁移。** 在 ChatCheckpointService 实现统一编码与 getLatest/put，去除历史 Service 依赖及区间逻辑。Entity 收敛为五字段，Mapper 使用现有 BaseMapper 完成写入与查询。put 写入后取得生成的 ID 与 createdAt 并返回 Checkpoint。普通 Spring 事务传播加入调用方事务。加入上述 V9 迁移，历史 Flyway 版本按原文件执行。
- [x] **11. 切换 PostgresSaver。** 依赖 CheckpointSaver。begin 在现有会话事务中读取 `getLatest(sessionId)`，有值取 `.state()`、无值返回空 Map，创建 Run 并写入当前提问。finishCompleted 在现有事务中写最终原始回答，`put(sessionId, runId, state)`，再提交 COMPLETED。将完成流程中因取消消息区间引用而失去用途的返回值一起简化。
- [x] **12. 切换 ReactAgent。** 从 `runStart.getState()` 还原 OverAllState，checkpointRestored 为 false 时初始化系统消息，再通过 updateState 追加当前提问。首次 beforeModel 前写入迭代 1。最终回答先通过 updateState 合入 messages，再把 `state.data()` 交给完成事务。提交成功后发布完成事件，异常和取消继续使用现有收尾路径。
- [x] **13. 清理失去调用者的历史恢复逻辑。** HistoryMessageService 的 `messagesByRun(sessionId)` 直接查询全部会话消息，移除 `messagesByRunAfter` 和其游标条件。移除 ConversationTranscript 的 `replay`、`replayTurn`，保留 `indexToolResults`、历史消息构造和复制。用全仓调用搜索核对每处删除。
- [x] **14. 运行定向测试并解决失败。** 执行步骤 8 的命令，预期全部通过，尤其确认回滚测试、首轮失败、工具回执展示和重启业务状态。
- [x] **15. 运行后端整体回归。** 执行 `mvn -pl backend/app -am '-Dtest=*Test,*IT' '-Dsurefire.failIfNoSpecifiedTests=false' test`，预期所有选中的单元和集成测试通过。检查消息格式、摘要、工具调用、MemoryStore 和历史查询的现有用例。
- [x] **16. 检查最终改动并提交。** 执行 `git diff --check`，核对原有未提交基线与本次增量。运行 `rg -n 'saveCheckPoint|restoreLatest|messagesByRunAfter|replayTurn|startMessageId|endMessageId|historySeq' backend --glob '*.java'`，预期运行时代码中的旧恢复入口已清理。提交本任务代码和测试，提交说明为 `refactor: persist complete agent state after successful calls`。

## 完成检查

- [x] 逐项对照设计的八条验证标准，引用实际测试结果。
- [x] 复核持久化只有一个完整状态读写路径，最终提交保持原子性，调用中途只有历史记录写入。
- [x] 复核五项 Review Focus 均有对应测试，核对本计划类型与方法名在实现中一致。
- [x] 完成所选执行方式要求的代码审阅，对有效发现修正并复验。
- [x] 向用户报告实现结果、测试结果及数据库切换前提。

## 实施验证记录

2026-12-05 已完成两个实施任务，提交为 `68c99a9` 和 `5e7fdd8`。

执行 `mvn -q -pl backend/app -am '-Dtest=*Test,*IT' '-Dsurefire.failIfNoSpecifiedTests=false' test`，退出码为 0，35 个测试通过，失败、错误、跳过均为 0。

- `OverAllStateTest` 5 个测试验证完整状态、消息归并、嵌套副本隔离和各类消息的空值元数据。
- `PostgresSaverIT` 14 个测试验证状态往返、整数范围、工具错误标志、成功边界、失败恢复、重启、事务回滚及重试、V9 表结构和会话隔离。
- 其余 16 个测试覆盖摘要、Hook、工具调用与长期记忆。
- 增补事务内连续读写测试，复现并修正 `INSERT RETURNING` 未刷新 MyBatis 查询缓存的问题。
- 实现沿用当前工作区并保存实施前基线；数据库写入采用带 `jsonb` 转换的 `INSERT RETURNING`，一次取得生成 ID 与创建时间。

V9 在旧会话数据已清空的前提下执行。验证使用临时 PostgreSQL 容器，实施未执行现有业务数据库清理。

独立最终审查发现的两处问题均已补充失败测试并修复，随后重新运行上述全套回归通过。

- `preservesFloatingPointTypesAfterJsonbNormalization` 验证科学计数法及 Double 极值经 PostgreSQL JSONB 往返后仍为 Double。序列化浮点数时保留至少一位小数。
- `detachesBinaryMediaInMessagesAndNestedToolResults` 验证直接附件与工具结果中的媒体字节分别复制，导出快照不受原状态和恢复状态修改影响。
- 取消后的历史提示改为“本轮已停止，已执行的步骤可在历史中查看。”，与成功快照恢复边界保持一致。

沿用已批准的范围：不做旧数据在线回填，不引入 Graph 节点续跑；外部工具已经产生的副作用不会因本轮未成功而回滚。
