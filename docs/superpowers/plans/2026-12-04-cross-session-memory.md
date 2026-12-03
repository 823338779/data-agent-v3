# MemoryStore Cross-Session Memory Implementation Plan

> 最新存储调整（2026-12-04）：用户要求通过框架 `DatabaseStore` 持久化到 PostgreSQL。`AgentConfiguration.memoryStore(DataSourceProperties)` 使用 `DatabaseStore.fromJdbcUrl(...)`，默认表为 `spring_ai_store`；`ChatService` 注入 Store 并传给 `RunnableConfig`。重启测试改为验证记忆与聊天历史均保留，同时验证业务连接池只有一个连接时也能保存和读取。下文 MemoryStore/重启清空的步骤及旧验证结果为历史记录，不代表当前存储语义。

> 执行调整（2026-12-04）：以用户后续“按示例代码实现”为准，沿用其新增的 `dev.tool.memory.GetLongTermMemory` 和 `SaveLongTermMemory`。最终接口为显式 namespace/key/value 的保存、读取两个工具；下文分页、deleteMemory、相关测试及 MemoryTools 类的步骤不再适用，已由示例接口测试替代。原有重启持久化测试改为验证 Store 清空而聊天历史保留。另按用户要求增加应用模块的 provided Lombok 依赖，并用 RequiredArgsConstructor 生成 ChatService 构造器。未将混有其他工作区修改的实现整体提交。

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 为当前单用户聊天应用接通共享 MemoryStore，使不同会话可以保存、读取、分页查看和删除用户明确指定的记忆。

**Architecture:** Spring 单例 MemoryStore 通过 Store 接口沿 ChatService → AgentRuntime 传入每轮 RunnableConfig。三个工具从 ToolContext 获取本轮配置并调用框架 Store；检查点和可见聊天记录继续使用原有 PostgreSQL 链路。

**Tech Stack:** Java 21、Spring Boot 4.2.0、Spring AI 2.1.0、Spring AI Alibaba 2.1.0.1、Python unittest、现有模型协议替身、Docker PostgreSQL 16。

**Spec:** [已批准设计](../specs/2026-12-04-cross-session-memory-design.md)。用户已在本次对话批准设计；设计文件中的“待审阅”是编写时状态。

## Global Constraints

- 所有会话共享一个 Spring 单例 `MemoryStore`，消费者依赖 `Store` 接口。
- `threadId` 使用当前会话 UUID；`user_id` 固定为 `local-user`。
- 命名空间固定为 `["users", "local-user", "memories"]`，由后端根据调用配置构造，不使用会话 ID。
- `saveMemory` 相同 key 整条替换，不隐式合并 JSON 字段；`getMemory` 无 key 时每页 20 条，并返回 `nextOffset`。
- 工具从 `AGENT_CONFIG_CONTEXT_KEY` 获取 RunnableConfig，再通过 `config.store()` 存取。
- 保存和删除只在用户明确要求后执行；规则由提示和技能指导，不宣称工具能判断自然语言授权。
- 不增加自动学习 Hook，不在每次请求中全量注入所有记忆。
- Store 工具操作立即生效，不随聊天业务事务回滚；重启后 Store 为空。
- 不再使用 `chat_memory` 和 `MemoryMapper`，不迁移旧记忆，不执行 DROP，不清理旧表和 Mapper。
- 不增加依赖、不调整版本、不增加前端页面、HTTP 记忆接口、向量检索、跨进程同步或版本冲突检测。
- 工作区已有大量未提交改动，部分目标文件已被修改；以当前文件为基础进行小范围增量修改。不得重置、覆盖或提交其他任务的改动。

## Review Focus

以下五类边界纳入所属任务的断言，不能只凭正常保存读取判断通过：

1. 新会话不知道 key：空参数枚举必须能跨过第 20 条，排序固定且无漏项、重复项（任务 1）。
2. 模型发送空 key、负 offset 或非对象 value：应明确失败且不改变记忆；不可将空 key 误当枚举（任务 1）。
3. 两个会话写不同 key，以及顺序覆盖同一 key：互不丢失，覆盖结果只包含新 JSON 字段（任务 1）。
4. Store 成功后模型失败及请求重试：Store 效果保留、可见轮次回滚、已提交请求不重新调用模型（任务 3）。
5. 重启后的旧会话仍有历史记忆回执：读取当前 Store 必须为空，普通对话历史仍可恢复（任务 3）。

## 文件与职责

所有路径相对于仓库 `E:/IdeaProjects/agent-root/react-agent-chat`。本计划仅创建本 Markdown 文件；下列改动均属于后续执行。

| 操作 | 路径 | 职责 |
| --- | --- | --- |
| 修改 | `backend/app/src/main/java/dev/reactchat/AgentConfiguration.java` | 注册 `Store longTermMemoryStore()`，返回唯一 MemoryStore |
| 修改 | `backend/app/src/main/java/dev/reactchat/ChatService.java` | 注入并传递 Store，保持业务事务和幂等分支 |
| 修改 | `backend/app/src/main/java/dev/reactchat/AgentRuntime.java` | 配置 Store、用户标识与新工具提示 |
| 新建 | `backend/app/src/main/java/dev/tool/MemoryTools.java` | 集中注册三个 FunctionToolCallback，封装共享的上下文和输入检查 |
| 修改 | `backend/app/src/main/java/dev/reactchat/TurnEvents.java` | 将记忆工具的结构化错误标为 failed，沿用现有记录链路 |
| 新建 | `tests/test_memory.py` | 复用 BackendTest，覆盖真实 HTTP → Agent → Store 链路 |
| 修改 | `tests/test_chat.py` | 在现有模型替身中增加默认关闭的“保存后故障”条件，复用已解析请求 |
| 修改 | `tests/test_data_tools.py` | 移除已被新测试完整替代的旧持久化记忆测试，不动 Git 测试 |
| 修改 | `skills/session-summarize/SKILL.md`、`skills/memory-organization/SKILL.md` | 替换旧工具引用，增加分页读取约定 |
| 修改 | `README.md` | 说明记忆生命周期、工具和失败语义，纠正旧记忆迁移说明 |

## 执行准备

- [ ] 阅读设计与本计划，检查 `git status --short`、目标文件差异和已有暂存内容；按 using-git-worktrees 技能判断是否需要隔离，确保执行位置包含当前依赖升级和检查点改动，不能直接使用缺少这些改动的 HEAD 副本。
- [ ] 从仓库根目录运行 `mvn -f backend/pom.xml -B package`，预期成功生成 `backend/app/target/react-agent-chat-0.1.0.jar`。
- [ ] 从仓库的 `tests` 目录运行 `python -B -m unittest test_chat test_data_tools.DataToolTest.test_discover_branches_without_selecting_a_branch test_data_tools.DataToolTest.test_git_tools_pin_one_commit_per_turn`，记录基线结果。旧 `test_memory_survives_restart` 引用不存在的 `memory` 工具，且预期与新设计冲突；不把它当新实现的正确行为。

## Task 1: 接通 Store 与三个记忆工具

**Files:** 修改上述三个装配/运行类、`TurnEvents.java`；新建 `MemoryTools.java` 和 `tests/test_memory.py`。

**Interfaces:**

- Consumes: 现有 `BackendTest.start_backend()`、`BackendTest.stream_events(path, question, token=None)`、`api(port, path, payload=None)`、`ModelHandler.next_tool(messages)` 的 `tool-fixture` 机制。
- Produces: `AgentConfiguration.longTermMemoryStore(): Store`；ChatService 构造器增加 `Store memoryStore` 参数。
- Produces: `AgentRuntime.run(UUID sessionId, String question, PostgresSaver postgresSaver, Store memoryStore, ChatModel model, List<ToolCallback> tools, List<Hook> hooks, TurnEvents events, Map<String,Object> toolContext): String throws Exception`，仅增加 Store 参数，其余调用行为不变。
- Produces: `MemoryTools` 为 `@Configuration(proxyBeanMethods=false)`，定义 `ToolCallback saveMemoryTool()`、`ToolCallback getMemoryTool()`、`ToolCallback deleteMemoryTool()` Bean，使用 FunctionToolCallback 注册 `saveMemory`、`getMemory`、`deleteMemory`；不再为每个工具额外建一层存储类。
- Input records: `SaveMemoryRequest(String key, Map<String,Object> value)`；`GetMemoryRequest(@ToolParam(required=false) String key, @ToolParam(required=false) Integer offset)`；`DeleteMemoryRequest(String key)`。
- Result JSON: 保存为 `{"operation":"saved","key":...,"value":...}`；读取为 `{"operation":"found","key":...,"value":...}`；缺失为 `{"operation":"not_found","key":...}`；删除为 `{"operation":"deleted","key":...}`。
- List JSON: `{"operation":"listed","items":[{"key":...,"value":...}],"nextOffset":...}`；没有下一页时 `nextOffset` 为 null。使用框架 namespace 精确匹配、按 key 升序、每页 20 条。
- Invalid result JSON: `{"code":"INVALID_ARGUMENT","message":...}` 或 `{"code":"MISSING_TOOL_CONTEXT","message":...}`；无上下文的工具调用不创建备用 Store。
- Produces: `public static boolean MemoryTools.failed(String toolName, String result)`，仅识别三个记忆工具回执的 code；TurnEvents 在既有 failed 条件中加入它。JSON 解码抛出的异常继续走现有异常记录分支。
- Test helpers: `MemoryTest(BackendTest).session(): str` 创建并返回 `/UUID/turns`；`.call(path, name, args, request_id=None): dict` 发送 `tool-fixture` 并返回完整 Turn；`.result(turn): dict` 解析唯一工具记录中的 JSON。

- [ ] **Step 1: 写真实调用的失败测试。** 在 `tests/test_memory.py` 定义 `MemoryTest`，复用 `ModelHandler` 而不修改公共测试服务器。新增以下测试和精确断言：

```python
# test_save_get_replace_and_delete_across_sessions
# A 保存 reply-style，B 读取；按既有规范先读再更新/删除。
self.assertEqual({"text": "简洁中文", "scope": "default"}, loaded["value"])
self.assertEqual({"text": "详细中文"}, replaced["value"])  # 不保留旧 scope
self.assertEqual("deleted", deleted["operation"])
self.assertEqual("not_found", missing["operation"])
# A 发送 test_chat.SECRET 后，未执行记忆读取的 B 问“代号是什么”仍回答“未知”。

# test_list_pages_and_invalid_arguments
self.assertEqual(20, len(page1["items"]))  # 保存 k00..k20，共 21 条
self.assertEqual(20, page1["nextOffset"])
self.assertEqual(["k20"], [item["key"] for item in page2["items"]])
self.assertIsNone(page2["nextOffset"])
self.assertEqual("INVALID_ARGUMENT", invalid["code"])
# key=""、key=" "、offset=-1、缺少 value 或 value 非对象均失败，现有条目保持不变。

# test_distinct_keys_from_concurrent_sessions
self.assertEqual({"one", "two"}, {item["key"] for item in listed["items"]})
# 用 ThreadPoolExecutor 同时通过不同会话保存，断言两个 HTTP 请求均成功。
```

- [ ] **Step 2: 运行并确认失败原因。** `mvn -f backend/pom.xml -B package` 后从仓库根目录运行 `python -B -m unittest discover -s tests -p test_memory.py -k test_save_get_replace_and_delete_across_sessions`，预期因为模型请求未注册 `saveMemory` 而失败。测试服务器断言可能表现为 HTTP 失败/超时；检查具体断言，不能把数据库未启动当作功能复现。
- [ ] **Step 3: 实现单例和配置传递。** `longTermMemoryStore()` 仅调用一次 `new MemoryStore()`；ChatService 保存 Store 字段并在现有 AgentRuntime 调用传入；RunnableConfig 添加 `.addMetadata("user_id", "local-user").store(memoryStore)`。不更改会话锁、检查点 Bean、事务、模型或 SSE 订阅逻辑。
- [ ] **Step 4: 实现工具。** 从 `AGENT_CONFIG_CONTEXT_KEY` 取得配置，校验 Store 和 user_id，命名空间使用配置中的 user_id 构造。三个工具共用此方法；校验 key 非空白、value 为对象、offset 非负。key 为 null 或未提供表示枚举，空白 key 表示错误；精确 key 查询不使用 offset。保存创建新 StoreItem 并复制 JSON Map/嵌套集合，读取只生成结果快照，不修改 Store 返回对象。
- [ ] **Step 5: 完成分页和错误状态。** 使用 `StoreSearchRequest` 的 namespace、`exactNamespace(true)`、`sortFields(List.of("key"))`、`ascending(true)`、`offset`、`limit(20)`；已核对当前依赖比较器支持 StoreItem.key，无需再实现排序。基于 totalCount 和实际返回条数计算 nextOffset。语义错误返回 code，TurnEvents 记录 failed；不把 not_found 当执行异常。
- [ ] **Step 6: 验证工具契约。** 在 `MemoryTest` 中使用本地 `MemoryModelHandler` 子类核对三个工具名称唯一，输入 schema 不暴露 namespace/user_id，getMemory 的 key/offset 非必填；其余调用委托公共 ModelHandler。向真实工具发送空 key、负 offset 和非对象 value，断言工具记录 status 为 failed 且后续枚举结果不变。缺少上下文分支通过代码审阅确认不会创建备用 Store，不为了无法从正常 HTTP 入口触发的内部条件新增测试运行器。
- [ ] **Step 7: 构建并运行新增测试。** `mvn -f backend/pom.xml -B package`；`python -B -m unittest discover -s tests -p test_memory.py`。预期任务 1 的全部测试通过，构建正常。
- [ ] **Step 8: 提交任务 1 增量。** 只暂存本任务新文件及本任务修改的 hunks；先 `git diff --cached --check` 并检查暂存 diff，再提交 `feat: add shared MemoryStore tools`。不能将已有依赖升级、检查点或 OfficeTool 暂存内容混入。

## Task 2: 对齐按需召回、技能与使用说明

**Files:** 修改 `AgentRuntime.java` 中记忆提示、`skills/session-summarize/SKILL.md`、`skills/memory-organization/SKILL.md`、`README.md` 和 `tests/test_memory.py`。

**Interfaces:**

- Consumes: 任务 1 的三个工具名称、参数和 JSON 结果；尤其是 `getMemory({})` 与 `getMemory({"offset":20})`。
- Produces: 提示和技能全部使用新工具，不再调用 `memory`；默认仍由模型按需读取，明确保存/更正/遗忘才修改。
- Test fixture: 扩展任务 1 的 `MemoryModelHandler(ModelHandler)`，设置 `MemoryTest.model_handler`；只识别本任务的候选/整理测试指令，其余委托 `super().next_tool(messages)`，不更改其他测试使用的 ModelHandler。`MemoryTest.setUp()` 在父实现后设置 `self.model.requests=[]` 与 `self.model.fail_summary=False`，以便沿用公共请求记录机制。

- [ ] **Step 1: 写失败检查。** 新增 `test_prompt_and_skills_use_store_tools`，读取真实 `read_skill` 工具输出，断言两份技能包含 getMemory 和 nextOffset、不再包含旧 `memory` 调用；检查实际模型请求的系统提示包含三个新工具名称和显式修改约定。新提示落地前应因旧名称而失败。
- [ ] **Step 2: 写只读流程检查。** 新增 `test_candidates_and_organization_do_not_write_memory`，协议替身按脚本读取技能和两页记忆后返回候选或建议；对比前后 key/value 列表完全相同，轮次 tools 不含 saveMemory/deleteMemory。普通聊天返回“收到”且 tools 为空。检查只说明应用未自动写入，不声称确定性替身验证了真实模型的所有自然语言判断。
- [ ] **Step 3: 执行红灯检查。** 构建后运行 `python -B -m unittest discover -s tests -p test_memory.py -k test_prompt_and_skills_use_store_tools`；确认失败来自旧工具名/提示。
- [ ] **Step 4: 更新系统提示和两份技能。** 指明需要确认当前记忆时先 getMemory；更新、删除前读取目标条目；枚举按 nextOffset 翻页直至 null。保持已有候选原话、范围分类和“建议不写入”要求；不修改 storage-classify 的内容边界，不增加自动调用 Hook。
- [ ] **Step 5: 更新 README。** 添加同进程 A 保存、B 读取的使用示例和三个工具参数；明确重启清空、旧聊天记录仍可见、工具效果独立于业务回滚、同 key 最后写入覆盖。删除旧 H2 迁移说明中要求导入 chat_memory 的部分，保留会话/轮次迁移说明。不改数据库脚本。
- [ ] **Step 6: 执行绿灯检查。** 构建后运行 `python -B -m unittest discover -s tests -p test_memory.py`；再从 `tests` 目录运行 `python -B -m unittest test_chat.ChatTest.test_chat_survives_restart_and_dispatches_tools`，预期技能发现、原有工具记录与新增只读流程检查均通过。
- [ ] **Step 7: 提交任务 2 增量。** 检查暂存 hunks 和空白后提交 `feat: align memory prompts and skills with Store tools`，仅包含本任务修改。

## Task 3: 验证重启、失败与重试边界，替换旧测试

**Files:** 修改 `tests/test_memory.py`、`tests/test_chat.py`、`tests/test_data_tools.py`；只有测试发现本功能缺陷时才修改对应生产代码。

**Interfaces:**

- Consumes: 任务 1 的工具结果与 .call/.result helper，任务 2 的 MemoryModelHandler，现有 BackendTest.sql/stop/start_backend/stream_events。
- Produces: 完整验收覆盖；原 `DataToolTest.test_memory_survives_restart` 的持久化预期由新测试替代，不保留调用旧 memory 工具的检查。
- Failure fixture: 在 `tests/test_chat.py` 的 `ModelHandler.do_POST()` 完成 body/messages 解析后、生成回复之前，增加默认关闭的 `getattr(self.server, "fail_after_memory_save", False)` 条件。仅当末条消息为工具回执，且 tool_call_id 对应前文 saveMemory 调用时返回 HTTP 400；其余请求继续原路径。失败测试在 finally 中关闭标志，不额外解析或重放 HTTP 请求体。

- [ ] **Step 1: 写生命周期测试。** 新增 `test_restart_clears_store_and_preserves_chat_history`：保存后记录 turns，停止/重启同一数据库上的后端，断言历史 turns 未丢、新查询为 not_found、枚举为空；另写入旧 chat_memory 文本并确认不会被加载。已知聊天 SECRET 仍能在原会话恢复。若需直接重置测试数据，只操作该测试独占的数据库。
- [ ] **Step 2: 写失败与幂等测试。** 新增 `test_failed_turn_keeps_memory_and_committed_retry_is_idempotent`：saveMemory 成功后让模型失败，HTTP 为 502、失败轮次不入库，另一会话 getMemory 仍读到值。相同 key 重试后只保留一条。另一个成功请求保留 requestId，重复提交后返回同样的 Turn，模型请求数不增加。
- [ ] **Step 3: 写流式与历史回执测试。** 新增 `test_streamed_tools_are_recorded_once`：stream_events 调用 save/get/delete，每轮恰有一个 tool、一个 done；工具名、参数与结果一致，done.tools 与 GET 历史中的 tools 相同。模型故障后的 SSE 若纳入该例，终态为 error 且没有 done。
- [ ] **Step 4: 运行边界测试。** 先构建，再运行 `python -B -m unittest discover -s tests -p test_memory.py`。若失败，记录具体 Store/检查点/工具记录差异，先修正根因，再仅复跑失败项及受影响项；不改成持久化 Store 来迎合测试。
- [ ] **Step 5: 替换过时测试。** 删除 `tests/test_data_tools.py` 中旧 `test_memory_survives_restart`，其保存、跨会话更新和重启语义已由新模块覆盖；将文件顶部描述改为实际 Git 工具职责。其余 Git fixtures 和测试保持原样。
- [ ] **Step 6: 运行最终回归。** 仓库根目录依次执行 `mvn -f backend/pom.xml -B clean package` 和 `python -B -m unittest discover -s tests`，预期全部通过。保留已有前端协议检查：`node --test frontend/test/turn-stream.test.mjs`，预期 0 failures；无需因本次后端/技能变更新增前端测试。
- [ ] **Step 7: 核对范围与提交。** `git diff --check`；对照设计的 8 项验收标准逐项记录结果，确认没有读取旧表、每轮 new Store、自动注入或多余依赖。仅提交任务 3 增量，消息 `test: verify MemoryStore restart and failure semantics`。

## 自检与执行交接

- 设计验收 1、2、3 → 任务 1；验收 4 → 任务 2；验收 5、6、7 → 任务 3；验收 8 → 三项任务使用同一协议替身和真实后端。
- 分页、无效参数、并发不同 key、失败保留、旧历史与空 Store 五项 Review Focus 均已有所属测试。
- 不测试或承诺真实模型永远正确选择工具；应用层保证共享实例、Store 操作语义和可验证的工具链路，提示/技能负责引导。
- 执行前需审阅本计划并选择执行方式：由当前 agent 按顺序实施，或逐任务使用子 agent 和独立审查。建议当前 agent 顺序实施：三个任务共享测试 fixture 和工具接口，改动集中。
- 当前交付范围为实施计划；没有实施业务代码或执行本计划中的构建、集成测试。

## 最终验证记录（2026-12-04）

- 以文首执行调整后的官方示例接口完成；应用模块通过 provided Lombok 依赖与 RequiredArgsConstructor 生成构造器。
- `mvn -f backend/pom.xml -B clean package`：成功。
- `python -B -m unittest discover -s tests`：13 项全部通过，146.113 秒。
- `node --test frontend/test/turn-stream.test.mjs`：3 项全部通过。
- 独立审查发现的两个 Store Bean 已修正；实际 Spring BeanFactory 类型注入测试先复现 NoUniqueBeanDefinitionException，再验证唯一共享实例。
- 工作区改动未提交，保留用户现有暂存与其他修改。真实模型对偏好整理的自然语言判断未验证；用户示例类原有的未使用导入未清理。

## PostgreSQL Store 验证记录（2026-12-04）

- 重启持久化测试先在原内存 Store 上失败：预期找到，实际未找到。
- 改为框架 DatabaseStore.fromJdbcUrl，默认 spring_ai_store 表，独立 JDBC 连接，ChatService 直接注入 Store。
- 干净构建通过；后端全量 13 项通过（150.977 秒）。
- 最终直接注入版本重新干净构建，并通过 5 项记忆专项复验（43.119 秒），包括重启恢复、单连接业务池、失败后保存效果保留、SSE 和唯一持久化 Store 注入。
