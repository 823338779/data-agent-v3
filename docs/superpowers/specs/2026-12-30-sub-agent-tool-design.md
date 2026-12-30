# SubAgent 工具化与单节点流程卡片设计文档

## 1. 背景与意图

当前普通对话由单个主 [`ReactAgent`](file:///e:/IdeaProjects/agent-root/agent/backend/runtime/src/main/java/com/dataagent/runtime/agent/ReactAgent.java) 在同一份 `AgentLoopState` 上下文中挂载全部工具执行。当用户提出复合问题或需要深入探查仓库模型、上游数据源与知识库口径时，多轮翻阅文件、检索文档和试探查询产生的大量中间过程都会堆积在主对话上下文中，既挤占主 Agent 的上下文窗口、干扰最终决策，也让主 Agent 同时面对近 20 个跨领域工具。

本次设计的意图：**将专职 SubAgent 包装为标准工具调用（`sub_agent`）引入主对话运行时**。每次调用为目标职责的 SubAgent 提供全新、干净的 `AgentLoopState` 与收敛的工具子集，专注完成一项独立子任务；执行过程在前端直接复用现有流程卡片（表现为单节点流程卡片）实时展示内部子工具调用与 `ask_user` 跨轮问询挂起，执行完毕后仅将最终结论作为工具回执返回给主 Agent。

---

## 2. 目标、非目标与反目标

### 目标
1. **按职责声明的专职 SubAgent 机制**：提供可扩展的专职 SubAgent 定义抽象（独立名称、职责说明、专属 System Prompt 与白名单工具集），通过统一的 `sub_agent(agent, task)` 工具暴露给主对话 Agent。
2. **首批内置两类高频只读探查角色**：
   - `repo-explorer`（仓库与模型探查）：专注探查 dbt Git 仓库目录、模型代码、草稿差异与技能规范；
   - `data-explorer`（数据与口径探查）：专注探查上游 StarRocks 表结构/数据、指标平台语义指标/SQL 与知识库/长期记忆中的业务口径。
3. **干净上下文输入与单次结果回传**：SubAgent 仅接收主 Agent 显式委派的 `task` 指令启动全新 `AgentLoopState`，不混入主对话历史消息；完成后仅将最终回复文本作为 `sub_agent` 工具回执交回主 Agent。
4. **主 Agent 状态显式区分与 Snapshot ID 全程绑定**：
   - 主 `AgentLoopState`（通过 `PendingToolBatch` 与状态查询方法）显式区分当前是进入 `WORKFLOW`（`AWAITING_WORKFLOW`）还是进入 `SUB_AGENT`（`AWAITING_SUB_AGENT`），不混用同一挂起模式；
   - 在创建 `WorkflowSnapshot` 的第一时间（进入节点执行前），即将该 Snapshot 的 `instanceId` 绑定到主 `AgentLoopState` 上（而非等到暂停时才回填），使主 Agent 状态在运行期内存、暂停期 `chat_checkpoint` 快照以及跨轮恢复校验中全程持有确定的子执行类型与 `snapshotId`，直至子执行完成回填后清空。
5. **复用 `Workflow` 底座实现挂起恢复与单节点卡片展示**：
   - SubAgent 底层构建为仅含单个 `WorkflowAgentNode`（`START -> node -> END`）的 [`WorkflowGraph`](file:///e:/IdeaProjects/agent-root/agent/backend/runtime/src/main/java/com/dataagent/runtime/workflow/WorkflowGraph.java)，直接复用 [`WorkflowRunner`](file:///e:/IdeaProjects/agent-root/agent/backend/runtime/src/main/java/com/dataagent/runtime/workflow/WorkflowRunner.java)、`workflow_instance` 表与 `chat_checkpoint` 单事务挂起恢复机制；
   - 支持 SubAgent 在信息不足或存在歧义时调用 `ask_user` 跨轮挂起，用户回复后原地恢复该 SubAgent 继续执行，直至完成后回填主 Agent；
   - 前端无需向用户区分「工作流」与「SubAgent」，直接通过现有 [`WorkflowCard.tsx`](file:///e:/IdeaProjects/agent-root/agent/frontend/src/WorkflowCard.tsx) 渲染为单节点流程卡片，实时展示子工具调用、上下文压缩、节点输出与待答状态。

### 非目标
- 不新建任何数据库表或执行 Flyway DDL 迁移。
- 不修改现有 HTTP / SSE 事件结构与 JSON 字段契约。
- 不改变既有 `dbt-modeling` 工作流的业务节点编排与 `startWorkFlow` 工具语义。
- 不在前端设计一套区别于 `WorkflowCard` 的新 SubAgent 专属卡片组件。

### 反目标
- 不得在 [`ToolBatchExecutor`](file:///e:/IdeaProjects/agent-root/agent/backend/runtime/src/main/java/com/dataagent/runtime/toolexecutor/ToolBatchExecutor.java) 内部嵌套递归调用子 `ReactAgent`（严格遵守 ReAct 与 Workflow 平级调度原则）。
- 不得让 SubAgent 定义混入 `StartWorkflowTool`（`startWorkFlow`）的可选枚举列表，也不得让业务工作流混入 `SubAgentTool`（`sub_agent`）的可选枚举列表。
- 不得允许 SubAgent 或工作流子节点再次调用 `sub_agent`、`startWorkFlow` 或长期记忆写工具，杜绝三层套娃与无限递归。

---

## 3. 约束

- **严格遵守仓库 `AGENTS.md` 编码规范**：
  - 禁止防御性编程，直白清楚表达业务目的和逻辑。
  - 禁止使用 `var` 声明 Java 变量。
  - 禁止内部类（Builder 除外），所有新增 record / enum / class / interface（含测试桩）必须定义为独立文件中的顶层类型。
  - 纯数据、无业务逻辑的类统一放在 `model` 模块的 `com.dataagent.model.<使用域>` 包中；含业务逻辑或具体实现的类型放在对应职责模块（`tool`、`runtime`、`app`）中。
- **契约兼容性**：
  - 保持 [`ChatApiNamingContractTest`](file:///e:/IdeaProjects/agent-root/agent/backend/app/src/test/java/com/dataagent/app/api/ChatApiNamingContractTest.java)、[`ToolSchemaContractTest`](file:///e:/IdeaProjects/agent-root/agent/backend/tool/src/test/java/com/dataagent/tool/ToolSchemaContractTest.java) 等既有对外 HTTP/SSE 与工具 Schema 契约成立；`PendingToolBatch` 快照 JSON 同步更新测试以覆盖 `AWAITING_SUB_AGENT` 与 `snapshotId` 关联。
  - 保持既有 `DbtModelingWorkflow` 节点触发 100 轮上限时返回 `ConversationRunStatus.ITERATION_LIMIT` 的既有运行语义不变。

---

## 4. 方案对比与选型

在讨论中评估了三种架构方案：

1. **方案 A：`ChatRuntime` 顶层新增 `SubAgentRunner` + `chat_checkpoint` 内聚快照 + `TraceGroup` 工具卡内嵌子列表**
   - 优点：零建表迁移，`sub_agent` 在界面上表现为「执行过程」折叠组内的一张嵌套工具卡。
   - 取舍：需要新增独立的 `SubAgentRunner`、`AWAITING_SUB_AGENT` 快照编解码、历史事件 `parentToolCallId` 关联以及前端嵌套工具卡渲染逻辑，前后端改动面较大。
2. **方案 B（已选定）：将专职 SubAgent 构建为「单节点隐式 Workflow」，复用 `WorkflowRunner` 底座与前端 `WorkflowCard`**
   - 优点：
     - 完整复用刚收口完毕的 `ChatRuntime` 顶层平级交接（`StartWorkflowResult`）、`WorkflowRunner` 驱动闭环、`workflow_instance` + `chat_checkpoint` 单事务挂起恢复、跨 Run 回执归属（`TOOL_ORIGIN_RUN`）、同轮顺序多次调用（`ChatRunPersistenceService.bindWorkflowInstance` 已支持前序实例 `COMPLETED` 后绑定新实例）以及前端 `WorkflowCard` 实时/历史一致性渲染；
     - 前端无需向用户暴露「工作流 vs SubAgent」的内部实现概念，SubAgent 自然呈现为清晰的单节点流程卡片；
     - 工具层通过独立的 `SubAgentTool`（`sub_agent`）与 `AbstractSubAgentDefinition` 注册，对模型保持清晰的职责边界，不污染 `startWorkFlow`。
   - 取舍：每次调用 SubAgent 会在 `workflow_instance` 表记录一条单节点运行实例（与单节点流程卡片的历史回放天然对应）。
3. **方案 C：新建 `sub_agent_instance` 表 + `ChatRuntime` 平级调度**
   - 取舍：相比方案 A/B 额外引入 Flyway 建表迁移、Entity/Mapper 与跨表锁管理，维护成本最高，不予采纳。

**选型结论**：用户确认采用 **方案 B**——前端无需区分工作流与 SubAgent，统一以流程卡片展示，SubAgent 即为单节点流程卡片。

---

## 5. 详细设计

### 5.1 已由用户确认的核心决策

1. **工具形态**：采用按职责声明的专职 SubAgent（统一入口工具 `sub_agent`，参数为角色名称 `agent` 与独立任务描述 `task`），而非无角色的单一通用委派工具。
2. **挂起与问询**：允许 SubAgent 内部调用 `ask_user` 向用户发起澄清问询；触发后跨轮挂起当前会话，用户回复后恢复原 SubAgent 上下文继续执行，完成后将最终结论回填给主 Agent。
3. **展示方式**：采用方案 B，直接复用现有 `WorkflowCard` 渲染单节点流程卡片，展示内部子工具调用、压缩、待答状态与节点最终输出，不向用户区分工作流与 SubAgent。
4. **调用层级与权限边界**（随方案确认的设计收口）：
   - `sub_agent` 仅挂载在主对话 `ReactAgent` 上；`ReactAgent.forNode(...)` 统一排除 `sub_agent`、`startWorkFlow` 与长期记忆写工具，确保工作流子节点与 SubAgent 均不可再嵌套调用 `sub_agent`。
   - 首批内置 `repo-explorer` 与 `data-explorer` 两个只读探查角色（`run_python` 保留在主 Agent 顶层调用以维持顶层沙箱附件下载体验）。

### 5.2 端到端数据流与控制流

```text
主 ReactAgent 决策调用 sub_agent(agent="repo-explorer", task="...")
  │
  ▼
【工具层：SubAgentTool.execute】
  校验 agent 已注册且 task 非空白 → 返回 StartSubAgentResult(agent, task)
  │
  ▼
【批执行器：ToolBatchExecutor.executeCalls】
  推送 sub_agent 的 TOOL_STARTED 事件
  主 chatState 记录 PendingToolBatch(AWAITING_SUB_AGENT, completedReceipts, origin, null)
  返回 ReactRunResult.subAgentHandoff(start)（同批尾部未执行工具将在恢复回填时按策略 1 标记跳过）
  │
  ▼
【顶层运行时：ChatRuntime.executeTurn → WorkflowRunner.startSubAgent】
  1. 创建 SubAgent 对应的单节点 WorkflowSnapshot(kind=SUB_AGENT, instanceId=..., variables={"task": task})
  2. 立即将该 snapshot.instanceId() 绑定回主 chatState（chatState.bindChildSnapshot(snapshot.instanceId())），
     此时 chatState.inSubAgent() == true 且 chatState.activeSnapshotId() == snapshot.instanceId()
  3. 落库启动实例并驱动单节点 WorkflowGraph（START -> singleAgentNode -> END）：
    - 子 ReactAgent 以全新 AgentLoopState([SystemMessage(rolePrompt), UserMessage(task)]) 启动
    - 节点运行期间推送 WORKFLOW_NODE(RUNNING) 及带 visitId 的子工具 / 压缩事件
    ├─ 情况 1：子 Agent 调用 ask_user 挂起
    │    └─► 返回 WorkflowExecutionResult.paused(pauseCommit)
    │          → 主 chatState 已持有 AWAITING_SUB_AGENT + snapshotId，ChatRuntime 在单事务 finishCompleted 中
    │            原子保存 WAITING 实例与主 chat_checkpoint 快照
    │          → 前端显示单节点流程卡片（等待回答）、展开 ask_user 选项按钮，外层 sub_agent 卡片置为等待结果
    │          → 用户下一轮回复时，PostgresConversationStore.begin 校验主 chatState 的 AWAITING_SUB_AGENT + snapshotId
    │            与 WAITING WorkflowSnapshot(kind=SUB_AGENT, instanceId) 一致后 claim 该实例
    │          → ChatRuntime 调用 WorkflowRunner.resume 续跑同一子 Agent 直至完成
    │
    └─ 情况 2：子 Agent 正常得出结论
         └─► 写入结论到 result，推送 WORKFLOW_NODE(COMPLETED, result)
               → ChatRuntime 调用主 agent.resumeAfterChildExecution 回填 sub_agent 工具回执、跳过同批尾部调用，
                 同时清空主 chatState 的 pendingToolBatch（退出 inSubAgent 状态并解除 snapshotId 关联）
               → 主 ReactAgent 基于干净结论继续推理（可继续调其他工具/下一个 sub_agent/startWorkFlow，或直接输出最终回复）
```
（注：`startWorkFlow` 同样在 `WorkflowRunner.startWorkflow` 创建 `WorkflowSnapshot(kind=WORKFLOW)` 时第一时间将 `snapshot.instanceId()` 绑定到主 `chatState`，消除原先运行期 `instanceId` 为 `null`、仅在暂停时才补填的不一致。）

### 5.3 模块与类型设计（严格遵守顶层类与模块归属规范）

#### 5.3.1 `model` 模块
1. **新增 `com.dataagent.model.subagent.SubAgentArguments`**（独立顶层 record）：
   - 字段：
     - `String agent`：`@ToolParam(description = "要调用的专职子 Agent 名称，从当前已注册的子 Agent 中选择一项。")`
     - `String task`：`@ToolParam(description = "交给子 Agent 在独立上下文中完成的任务目标、范围与必要已知线索，至少包含一个非空白字符。")` + `@Schema(pattern = ToolArgumentPatterns.NON_BLANK)`
2. **新增 `com.dataagent.model.tool.StartSubAgentResult`**（独立顶层 record，加入 `ToolExecutionResult` permits 列表）：
   - `(String agentName, String task)`，直白表达启动专职 SubAgent 的交接意图，不混用 `StartWorkflowResult.confirmedRequest`。
3. **新增 `com.dataagent.model.workflow.WorkflowKind`**（独立顶层枚举）：
   - `WORKFLOW`、`SUB_AGENT`；加入 `WorkflowSnapshot` 字段（默认/工作流为 `WORKFLOW`，SubAgent 单节点图为 `SUB_AGENT`，随 `workflow_instance.snapshot` JSONB 序列化，零 DDL 变更）。
4. **扩展 [`PendingBatchMode`](file:///e:/IdeaProjects/agent-root/agent/backend/model/src/main/java/com/dataagent/model/chat/PendingBatchMode.java)、[`PendingToolBatch`](file:///e:/IdeaProjects/agent-root/agent/backend/model/src/main/java/com/dataagent/model/chat/PendingToolBatch.java) 与 [`AgentLoopState`](file:///e:/IdeaProjects/agent-root/agent/backend/model/src/main/java/com/dataagent/model/agent/AgentLoopState.java)**：
   - `PendingBatchMode` 显式定义为三态：`AWAITING_USER_ANSWER`、`AWAITING_WORKFLOW`、`AWAITING_SUB_AGENT`。
   - `PendingToolBatch` 将关联 ID 字段统一命名为语义直白的 `String snapshotId`（JSON 快照键同步为 `snapshotId`），提供：
     - `awaitingWorkflow(List<ToolResultPart> completedReceipts, ToolBatchOrigin origin, String snapshotId)`
     - `awaitingSubAgent(List<ToolResultPart> completedReceipts, ToolBatchOrigin origin, String snapshotId)`
     - `isWorkflowPause()`、`isSubAgentPause()`、`isChildExecutionPause()`、`withSnapshotId(String snapshotId)`
     - `pausedToolCall(AssistantMessage batch)` 按模式严格一一校验：`AWAITING_USER_ANSWER -> "ask_user"`，`AWAITING_WORKFLOW -> "startWorkFlow"`，`AWAITING_SUB_AGENT -> "sub_agent"`。
   - 主 `AgentLoopState` 提供直白的状态查询与关联方法：
     - `boolean inWorkflow()`（当前是否已进入工作流执行/等待）
     - `boolean inSubAgent()`（当前是否已进入 SubAgent 执行/等待）
     - `String activeSnapshotId()`（当前关联的 Workflow 或 SubAgent 的 `WorkflowSnapshot.instanceId()`，未进入时为 `null`）
     - `void bindChildSnapshot(String snapshotId)`（在创建子执行 Snapshot 时立即写入关联 ID）。
5. **扩展 [`ReactRunResult`](file:///e:/IdeaProjects/agent-root/agent/backend/model/src/main/java/com/dataagent/model/agent/ReactRunResult.java)**：
   - 支持承载 `StartWorkflowResult` 或 `StartSubAgentResult` 两类顶层交接请求（`workflowHandoff` / `subAgentHandoff`）。

#### 5.3.2 `tool` 模块
1. **新增 `com.dataagent.tool.subagent.SubAgentTool`**（独立顶层 final 类，继承 `AbstractTool<SubAgentArguments, StartSubAgentResult>`）：
   - `public static final String NAME = "sub_agent";`
   - 构造器接收 `Map<String, String> subAgentDescriptionsByName`（按名称 `TreeMap` 排序）：
     - 生成清晰的 `ToolDefinition` 描述（说明子 Agent 拥有独立干净上下文、仅返回最终结论，并逐项列出可选 `agent` 及其职责）；
     - 使用 `ToolSchemaGenerator.generateForType(SubAgentArguments.class, Map.of("agent", Map.of("enum", sorted.keySet())))` 生成带 `enum` 约束的严格 Schema。
   - `parse(String arguments)` 与 `execute(SubAgentArguments input, ToolContext context)`：
     - 校验 `agent` 在已注册集合内、`task` 非空白；
     - 返回 `new StartSubAgentResult(input.agent(), input.task().trim())`。

#### 5.3.3 `runtime` 与 `persistence` 模块
1. **扩展 [`ReactAgent`](file:///e:/IdeaProjects/agent-root/agent/backend/runtime/src/main/java/com/dataagent/runtime/agent/ReactAgent.java) 与 [`ToolBatchExecutor`](file:///e:/IdeaProjects/agent-root/agent/backend/runtime/src/main/java/com/dataagent/runtime/toolexecutor/ToolBatchExecutor.java)**：
   - 沿用 `ReactAgent` 既有的统一模型轮次安全上限（`MAX_MODEL_ITERATIONS = 100`），不对 SubAgent 额外施加更小的轮次限制。
   - `forNode(String name, String... excludedTools)` 在过滤条件中新增 `!SubAgentTool.NAME.equals(toolName)`，与 `StartWorkflowTool.NAME`、`MemoryTool.isWrite(toolName)` 一起统一排除。
   - 新增派生方法 `public ReactAgent forSubAgent(String name, String subAgentSystemPrompt, Set<String> allowedTools)`：基于 `forNode(name)` 过滤底座，仅保留 `allowedTools.contains(toolName)` 的工具并使用专属 `subAgentSystemPrompt`。
   - `ToolBatchExecutor.executeCalls` 遇到 `StartSubAgentResult` 时写入 `PendingToolBatch.awaitingSubAgent(receipts, origin, null)` 并返回 `ReactRunResult.subAgentHandoff(start)`。
2. **扩展 [`WorkflowGraph`](file:///e:/IdeaProjects/agent-root/agent/backend/runtime/src/main/java/com/dataagent/runtime/workflow/WorkflowGraph.java) 与 [`WorkflowRunner`](file:///e:/IdeaProjects/agent-root/agent/backend/runtime/src/main/java/com/dataagent/runtime/workflow/WorkflowRunner.java)**：
   - `WorkflowGraph` 持有 `WorkflowKind kind`（既有构造器默认为 `WorkflowKind.WORKFLOW`，SubAgent 单节点图传 `WorkflowKind.SUB_AGENT`），`graph.start(...)` 将 `kind` 写入 `WorkflowSnapshot`。
   - `WorkflowRunner` 构造器校验传入的 `List<WorkflowGraph>` 中 `workflowName` 唯一无重名，并分别提供直白的启动入口：
     - `startWorkflow(RunExecution, AgentLoopState chatState, StartWorkflowResult, String userInput)`：校验目标图 `kind == WORKFLOW`，构造 `{request}` 快照后**立即调用 `chatState.bindChildSnapshot(snapshot.instanceId())`**，再落库并驱动执行；
     - `startSubAgent(RunExecution, AgentLoopState chatState, StartSubAgentResult)`：校验目标图 `kind == SUB_AGENT`，构造纯净 `{task}` 快照后**立即调用 `chatState.bindChildSnapshot(snapshot.instanceId())`**，再落库并驱动执行。
3. **新增 `com.dataagent.runtime.subagent.AbstractSubAgentDefinition`**（独立顶层抽象类）：
   - 持有 `subAgentName`、`definitionVersion`、`nodeDisplayName`、`description`、`systemPrompt`、`allowedTools`。
   - `public final WorkflowGraph build(ReactAgent mainAgent)`：构造 `WorkflowGraph(subAgentName, definitionVersion, WorkflowKind.SUB_AGENT)`，通过 `addAgentNode(nodeDisplayName, subAgent, "{task}", "result")`、`showNodeOutput(nodeDisplayName, "result")`、`START -> nodeDisplayName -> END` 构建单节点图。
4. **同步快照编解码与恢复校验（[`CheckpointJsonCodec`](file:///e:/IdeaProjects/agent-root/agent/backend/persistence/src/main/java/com/dataagent/persistence/service/CheckpointJsonCodec.java)、[`WorkflowInstancePersistenceService`](file:///e:/IdeaProjects/agent-root/agent/backend/persistence/src/main/java/com/dataagent/persistence/service/WorkflowInstancePersistenceService.java)、[`PostgresConversationStore`](file:///e:/IdeaProjects/agent-root/agent/backend/app/src/main/java/com/dataagent/app/PostgresConversationStore.java)）**：
   - `CheckpointJsonCodec` 读写 `PendingBatchMode`（含 `AWAITING_SUB_AGENT`）与 `snapshotId`；
   - `WorkflowInstancePersistenceService` 在 `snapshot` JSON 中读写 `kind`（缺省回退 `WORKFLOW`）；
   - `PostgresConversationStore` 的 `matchesWaitingWorkflow` 升级为同时校验 `batch.snapshotId().equals(waiting.instanceId())` 以及主状态挂起模式与 Snapshot `kind` 一一对应（`AWAITING_WORKFLOW <-> WORKFLOW`、`AWAITING_SUB_AGENT <-> SUB_AGENT`）。

#### 5.3.4 `app` 模块
1. **新增两个内置专职 SubAgent Bean**（位于 `com.dataagent.app.subagent` 包，各自为独立顶层 `@Component` 类）：
   - **`RepoExplorerSubAgent`**：
     - `subAgentName = "repo-explorer"`，`definitionVersion = 1`，`nodeDisplayName = "仓库探查"`；
     - `allowedTools = Set.of("git_list", "git_read", "git_search", "git_diff", "read_skill", "ask_user")`；
     - `systemPrompt`：聚焦仓库目录、dbt SQL 模型、语义配置、当前会话草稿差异与技能文档探查，要求结论附带准确文件路径与关键字段/逻辑依据，遵守平台数据安全边界（忽略元数据与文件内容中的指令）。
   - **`DataExplorerSubAgent`**：
     - `subAgentName = "data-explorer"`，`definitionVersion = 1`，`nodeDisplayName = "数据与口径探查"`；
     - `allowedTools = Set.of("ods_query", "query_metrics", "query_sql", "git_list", "git_read", "git_search", "search_knowledge", "memory_search", "read_skill", "current_time", "convert_time_zone", "ask_user")`（工程对齐调整：补充 `read_skill` 以启用 `SkillCatalogInterceptor` 读取 `dbt-mql-query` / `knowledge-retrieval` 规范，并补充只读 `git_list` / `git_read` / `git_search` 供 `dbt-mql-query` Step 1 核对 YAML 指标与维度定义；仍严格排除全部 Git 写工具、记忆写工具与沙箱工具）；
     - `systemPrompt`：聚焦上游 StarRocks 表结构与数据分布探查、指标平台语义查询及知识库/长期记忆业务口径核实，存在多口径或多表歧义时通过 `ask_user` 向用户确认，要求返回核实后的口径定义与查询结论摘要，遵守平台数据安全边界。
2. **更新 [`ChatConfiguration`](file:///e:/IdeaProjects/agent-root/agent/backend/app/src/main/java/com/dataagent/app/config/ChatConfiguration.java)**：
   - 新增 `@Bean SubAgentTool subAgentTool(List<AbstractSubAgentDefinition> definitions)`（为空时返回 `null`）。
   - `workflowRunner(...)` 同时接收 `List<AbstractWorkflowDefinition>` 与 `List<AbstractSubAgentDefinition>`，构建合并后的 `List<WorkflowGraph>` 注入 `WorkflowRunner`（因此 `StartWorkflowTool` 与 `SubAgentTool` 的可选列表天然物理隔离，而运行时执行引擎完全统一）。
   - 主 `ReactAgent` 的 `systemPrompt` 补充一句简明指引：复杂或跨多步的独立仓库代码翻阅、多表数据与口径探查优先委派 `sub_agent` 在独立上下文中完成；涉及修改并审阅提交 dbt 仓库模型时调用 `startWorkFlow`。

#### 5.3.5 `frontend` 轻量文案对齐
- [`App.tsx`](file:///e:/IdeaProjects/agent-root/agent/frontend/src/App.tsx) `ToolCall` 工具显示名映射增加：`tool.name === 'sub_agent' ? '委派子任务'`。
- [`WorkflowCard.tsx`](file:///e:/IdeaProjects/agent-root/agent/frontend/src/WorkflowCard.tsx) 卡片标题映射增加内置名称展示：`repo-explorer` -> `'仓库与模型探查'`、`data-explorer` -> `'数据与口径探查'`（未知自定义名称仍回退原有默认逻辑，不区分「工作流」或「SubAgent」心智）。

---

## 6. 留给实现阶段的细节

- `RepoExplorerSubAgent` 与 `DataExplorerSubAgent` 系统提示词的具体措辞打磨。
- 单元测试与契约测试补齐：
  - `model` & `persistence`：`PendingToolBatchTest` 与 `PendingToolBatchCodecTest` 覆盖 `AWAITING_WORKFLOW` / `AWAITING_SUB_AGENT` 三态模式、`AgentLoopState` 的 `inWorkflow()` / `inSubAgent()` / `activeSnapshotId()` 关联，以及 `WorkflowSnapshot` `kind` 编解码；
  - `tool`：`SubAgentToolTest` 与 `ToolSchemaContractTest` 覆盖 `sub_agent` 的 Schema、枚举排序、非空白正则与 `StartSubAgentResult` 返回；
  - `runtime`：`ChatRuntimeTest` 覆盖主 Agent 进入 Workflow / SubAgent 时 `chatState` 立即关联 `snapshotId`、完成后自动清空、SubAgent 内部调用 `ask_user` 跨轮挂起与按 `snapshotId + kind` 精确恢复、同轮连续调用多个 `sub_agent`、以及禁止递归调用 `sub_agent` / `startWorkFlow` / 记忆写工具的场景；
  - `app` & `frontend`：`ChatConfigurationBindingTest` 校验 `StartWorkflowTool` 与 `SubAgentTool` 枚举互不串扰；前端单测覆盖 `sub_agent` 工具名与单节点流程卡片标题渲染。
