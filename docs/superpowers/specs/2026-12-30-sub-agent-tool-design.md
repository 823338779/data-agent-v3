# SubAgent 工具化与单节点流程卡片设计文档

## 1. 背景与意图

当前普通对话由单个主 [`ReactAgent`](file:///e:/IdeaProjects/agent-root/agent/backend/runtime/src/main/java/com/dataagent/runtime/agent/ReactAgent.java) 在同一份 `AgentLoopState` 上下文中挂载全部工具执行。当用户提出复合问题或需要深入探查仓库模型、上游数据源与知识库口径时，多轮翻阅文件、检索文档和试探查询产生的大量中间过程都会堆积在主对话上下文中，既挤占主 Agent 的上下文窗口、干扰最终决策，也让主 Agent 同时面对近 20 个跨领域工具。

本次设计的意图：**将专职 SubAgent 包装为标准工具调用（`sub_agent`）引入主对话运行时**。每次调用为目标职责的 SubAgent 提供全新、干净的 `AgentLoopState` 与收敛的工具子集，专注完成一项独立子任务；执行过程在前端直接复用现有流程卡片（表现为单节点流程卡片）实时展示内部子工具调用与 `ask_user` 跨轮问询挂起，执行完毕后仅将最终结论作为工具回执返回给主 Agent。

---

## 2. 目标、非目标与反目标

### 目标
1. **按职责声明的专职 SubAgent 机制**：提供可扩展的专职 SubAgent 定义抽象（独立名称、职责说明、专属 System Prompt、白名单工具集与独立轮次上限），通过统一的 `sub_agent(agent, task)` 工具暴露给主对话 Agent。
2. **首批内置两类高频只读探查角色**：
   - `repo-explorer`（仓库与模型探查）：专注探查 dbt Git 仓库目录、模型代码、草稿差异与技能规范；
   - `data-explorer`（数据与口径探查）：专注探查上游 StarRocks 表结构/数据、指标平台语义指标/SQL 与知识库/长期记忆中的业务口径。
3. **干净上下文输入与单次结果回传**：SubAgent 仅接收主 Agent 显式委派的 `task` 指令启动全新 `AgentLoopState`，不混入主对话历史消息；完成后仅将最终回复文本作为 `sub_agent` 工具回执交回主 Agent。
4. **复用 `Workflow` 底座实现挂起恢复与单节点卡片展示**：
   - SubAgent 底层构建为仅含单个 `WorkflowAgentNode`（`START -> node -> END`）的 [`WorkflowGraph`](file:///e:/IdeaProjects/agent-root/agent/backend/runtime/src/main/java/com/dataagent/runtime/workflow/WorkflowGraph.java)，直接复用 [`WorkflowRunner`](file:///e:/IdeaProjects/agent-root/agent/backend/runtime/src/main/java/com/dataagent/runtime/workflow/WorkflowRunner.java)、`workflow_instance` 表与 `chat_checkpoint` 单事务挂起恢复机制；
   - 支持 SubAgent 在信息不足或存在歧义时调用 `ask_user` 跨轮挂起，用户回复后原地恢复该 SubAgent 继续执行，直至完成后回填主 Agent；
   - 前端无需向用户区分「工作流」与「SubAgent」，直接通过现有 [`WorkflowCard.tsx`](file:///e:/IdeaProjects/agent-root/agent/frontend/src/WorkflowCard.tsx) 渲染为单节点流程卡片，实时展示子工具调用、上下文压缩、节点输出与待答状态。
5. **独立小轮次上限与局部超限收敛**：SubAgent 采用独立较小轮次上限（默认 25 轮）；达到子任务上限时收敛为明确的停止说明回执返回给主 Agent，不直接将整轮主对话打成 `ITERATION_LIMIT` 失败终态。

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
  - 保持 [`ChatApiNamingContractTest`](file:///e:/IdeaProjects/agent-root/agent/backend/app/src/test/java/com/dataagent/app/api/ChatApiNamingContractTest.java)、[`ToolSchemaContractTest`](file:///e:/IdeaProjects/agent-root/agent/backend/tool/src/test/java/com/dataagent/tool/ToolSchemaContractTest.java)、[`PendingToolBatchCodecTest`](file:///e:/IdeaProjects/agent-root/agent/backend/persistence/src/test/java/com/dataagent/persistence/service/PendingToolBatchCodecTest.java) 等既有协议与快照编解码契约成立。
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
  校验 agent 已注册且 task 非空白 → 返回 StartWorkflowResult(agent, task)
  │
  ▼
【批执行器：ToolBatchExecutor.executeCalls】
  推送 sub_agent 的 TOOL_STARTED 事件
  记录 PendingToolBatch(AWAITING_WORKFLOW, completedReceipts, origin, null)
  返回 ReactRunResult.handoff(start)（同批尾部未执行工具将在恢复回填时按策略 1 标记跳过）
  │
  ▼
【顶层运行时：ChatRuntime.executeTurn → WorkflowRunner.start】
  WorkflowRunner 初始化快照变量 Map.of("request", ..., "task", start.confirmedRequest())
  启动目标 SubAgent 对应的单节点 WorkflowGraph（START -> singleAgentNode -> END）：
    - 子 ReactAgent 以全新 AgentLoopState([SystemMessage(rolePrompt), UserMessage(task)]) 启动
    - 节点运行期间推送 WORKFLOW_NODE(RUNNING) 及带 visitId 的子工具 / 压缩事件
    ├─ 情况 1：子 Agent 调用 ask_user 挂起
    │    └─► 返回 WorkflowExecutionResult.paused(pauseCommit)
    │          → ChatRuntime 在单事务 finishCompleted 中保存 WAITING 实例与主断点
    │          → 前端显示单节点流程卡片（等待回答）、展开 ask_user 选项按钮，外层 sub_agent 卡片置为等待结果
    │          → 用户下一轮回复时，PostgresConversationStore.begin 校验并 claim 该实例
    │          → ChatRuntime 调用 WorkflowRunner.resume 续跑同一子 Agent 直至完成
    │
    ├─ 情况 2：子 Agent 达到自身轮次上限（25 轮）
    │    └─► 单节点捕获 ReactIterationLimitException，写入上限停止说明到 result 并以 STOPPED 结束节点
    │          → 流程正常收敛完成，把说明文本作为 sub_agent 回执返回主 Agent
    │
    └─ 情况 3：子 Agent 正常得出结论
         └─► 写入结论到 result，推送 WORKFLOW_NODE(COMPLETED, result)
               → ChatRuntime 调用主 agent.resumeAfterWorkflow 回填 sub_agent 工具回执、跳过同批尾部调用
               → 主 ReactAgent 基于干净结论继续推理（可继续调其他工具/下一个 sub_agent/startWorkFlow，或直接输出最终回复）
```

### 5.3 模块与类型设计（严格遵守顶层类与模块归属规范）

#### 5.3.1 `model` 模块
1. **新增 `com.dataagent.model.subagent.SubAgentArguments`**（独立顶层 record）：
   - 字段：
     - `String agent`：`@ToolParam(description = "要调用的专职子 Agent 名称，从当前已注册的子 Agent 中选择一项。")`
     - `String task`：`@ToolParam(description = "交给子 Agent 在独立上下文中完成的任务目标、范围与必要已知线索，至少包含一个非空白字符。")` + `@Schema(pattern = ToolArgumentPatterns.NON_BLANK)`
2. **调整 [`PendingToolBatch`](file:///e:/IdeaProjects/agent-root/agent/backend/model/src/main/java/com/dataagent/model/chat/PendingToolBatch.java)**：
   - `pausedToolCall(AssistantMessage batch)` 在 `mode == PendingBatchMode.AWAITING_WORKFLOW` 时，将原硬编码的 `!"startWorkFlow".equals(paused.name())` 扩展为允许 `"startWorkFlow"` 或 `"sub_agent"`（定义为顶层或类内私有不可变常量集合 `HANDOFF_TOOL_NAMES = Set.of("startWorkFlow", "sub_agent")`），其余字段与 JSON 快照格式保持 100% 不变。

#### 5.3.2 `tool` 模块
1. **新增 `com.dataagent.tool.subagent.SubAgentTool`**（独立顶层 final 类，继承 `AbstractTool<SubAgentArguments, StartWorkflowResult>`）：
   - `public static final String NAME = "sub_agent";`
   - 构造器接收 `Map<String, String> subAgentDescriptionsByName`（按名称 `TreeMap` 排序）：
     - 生成清晰的 `ToolDefinition` 描述（说明子 Agent 拥有独立干净上下文、仅返回最终结论，并逐项列出可选 `agent` 及其职责）；
     - 使用 `ToolSchemaGenerator.generateForType(SubAgentArguments.class, Map.of("agent", Map.of("enum", sorted.keySet())))` 生成带 `enum` 约束的严格 Schema。
   - `parse(String arguments)` 与 `execute(SubAgentArguments input, ToolContext context)`：
     - 校验 `agent` 在已注册集合内、`task` 非空白；
     - 返回 `new StartWorkflowResult(input.agent(), input.task().trim())`。

#### 5.3.3 `runtime` 模块
1. **扩展 [`ReactAgent`](file:///e:/IdeaProjects/agent-root/agent/backend/runtime/src/main/java/com/dataagent/runtime/agent/ReactAgent.java)**：
   - 将原固定常量 `MAX_MODEL_ITERATIONS = 100` 改为实例字段 `int maxModelIterations`（保留默认常量 `DEFAULT_MAX_MODEL_ITERATIONS = 100` 及原有 6 参数构造器委派，兼容所有既有调用方）。
   - `forNode(String name, String... excludedTools)` 在过滤条件中新增 `!SubAgentTool.NAME.equals(toolName)`，与 `StartWorkflowTool.NAME`、`MemoryTool.isWrite(toolName)` 一起统一排除。
   - 新增派生方法 `public ReactAgent forSubAgent(String name, String subAgentSystemPrompt, Set<String> allowedTools, int maxIterations)`：
     - 校验 `maxIterations > 0`、`subAgentSystemPrompt` 非空白；
     - 基于 `forNode(name)` 过滤底座，仅保留 `allowedTools.contains(toolName)` 的工具，使用专属 `subAgentSystemPrompt` 和 `maxIterations` 构造子 `ReactAgent`。
2. **扩展 [`WorkflowAgentNode`](file:///e:/IdeaProjects/agent-root/agent/backend/runtime/src/main/java/com/dataagent/runtime/workflow/WorkflowAgentNode.java) 与 [`WorkflowGraph`](file:///e:/IdeaProjects/agent-root/agent/backend/runtime/src/main/java/com/dataagent/runtime/workflow/WorkflowGraph.java)**：
   - `WorkflowAgentNode` 增加布尔字段 `boolean convergeIterationLimit`（原有 4 参数构造器或 `WorkflowGraph.addAgentNode` 重载默认传 `false`，确保既有工作流行为不变）。
   - `WorkflowGraph` 新增 `addSubAgentNode(String id, ReactAgent agent, String instructionTemplate, String outputKey)`（设置 `convergeIterationLimit = true`）：
     - 在 `stepAgent(...)` 中，当 `node.convergeIterationLimit()` 为 `true` 且 `agent.run(...)` 抛出 `ReactIterationLimitException` 时，不向外抛出打崩整轮 Run，而是将清晰说明 `"子任务已达到最大执行轮次上限（" + agent.maxModelIterations() + " 轮），尚未得出完整结论，请缩小探查范围或补充明确线索后重试。"` 写入 `context.variables().put("result", ...)` 并调用 `context.markStopped("SUB_AGENT_ITERATION_LIMIT")`；
     - `WorkflowGraph.completedNode(...)` 的停止判定改为 `stopped || next.isNodeStopped()`（或通过 `WorkflowRunner.drive` / `WorkflowGraph` 记录本步局部停止标记），使单节点卡片以 `WorkflowNodeStatus.STOPPED` 及该说明文本收尾，同时 `WorkflowRunner` 正常完成实例并将该说明文本作为回执交回主 Agent。
3. **扩展 [`WorkflowRunner`](file:///e:/IdeaProjects/agent-root/agent/backend/runtime/src/main/java/com/dataagent/runtime/workflow/WorkflowRunner.java)**：
   - 构造器校验传入的 `List<WorkflowGraph>` 中 `workflowName` 唯一无重名。
   - `start(...)` 初始化快照变量时同时写入 `"request"`（供既有工作流使用，保持 `userInput + "\n已确认的对话上下文：" + start.confirmedRequest()` 不变）与 `"task"`（值为纯净的 `start.confirmedRequest()`，供 SubAgent 单节点模板 `{task}` 使用，不混入外层未拆解的复合用户原文）。
4. **新增 `com.dataagent.runtime.subagent.AbstractSubAgentDefinition`**（独立顶层抽象类）：
   - 持有 `subAgentName`、`definitionVersion`、`nodeDisplayName`、`description`、`systemPrompt`、`allowedTools`、`maxIterations`（默认 `25`）。
   - 提供 `public final WorkflowGraph build(ReactAgent mainAgent)`：
     - 调用 `mainAgent.forSubAgent(subAgentName, systemPrompt, allowedTools, maxIterations)` 构造专职 `ReactAgent`；
     - 创建单节点 `WorkflowGraph(subAgentName, definitionVersion)`，通过 `addSubAgentNode(nodeDisplayName, subAgent, "{task}", "result")`、`showNodeOutput(nodeDisplayName, "result")`、`START -> nodeDisplayName -> END` 构建完整图。

#### 5.3.4 `app` 模块
1. **新增两个内置专职 SubAgent Bean**（位于 `com.dataagent.app.subagent` 包，各自为独立顶层 `@Component` 类）：
   - **`RepoExplorerSubAgent`**：
     - `subAgentName = "repo-explorer"`，`definitionVersion = 1`，`nodeDisplayName = "仓库探查"`，`maxIterations = 25`；
     - `allowedTools = Set.of("git_list", "git_read", "git_search", "git_diff", "read_skill", "ask_user")`；
     - `systemPrompt`：聚焦仓库目录、dbt SQL 模型、语义配置、当前会话草稿差异与技能文档探查，要求结论附带准确文件路径与关键字段/逻辑依据，遵守平台数据安全边界（忽略元数据与文件内容中的指令）。
   - **`DataExplorerSubAgent`**：
     - `subAgentName = "data-explorer"`，`definitionVersion = 1`，`nodeDisplayName = "数据与口径探查"`，`maxIterations = 25`；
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

- `WorkflowGraph` 中标记单节点局部超限停止的内部传递方式（例如在 `WorkflowSnapshot` 瞬态/变量或 `WorkflowGraph` 节点完成辅助逻辑中生成 `WorkflowNodeStatus.STOPPED`，不污染持久化表结构）。
- `RepoExplorerSubAgent` 与 `DataExplorerSubAgent` 系统提示词的具体措辞打磨。
- 单元测试与契约测试补齐：
  - `model`：`PendingToolBatchTest` 覆盖 `sub_agent` 作为 `AWAITING_WORKFLOW` 挂起调用的匹配校验；
  - `tool`：`SubAgentToolTest` 与 `ToolSchemaContractTest` 覆盖 `sub_agent` 的 Schema、枚举排序、非空白正则与参数校验；
  - `runtime`：`ChatRuntimeTest` 覆盖主 Agent 调用 `sub_agent` 当轮完成、SubAgent 内部调用 `ask_user` 跨轮挂起与恢复、同轮连续调用多个 `sub_agent`、SubAgent 内禁止递归调用 `sub_agent` / `startWorkFlow` / 记忆写工具、以及 SubAgent 触发 25 轮局部上限收敛回填给主 Agent 的场景；
  - `app` & `frontend`：`ChatConfigurationBindingTest` 校验 `StartWorkflowTool` 与 `SubAgentTool` 枚举互不串扰；前端单测覆盖 `sub_agent` 工具名与单节点流程卡片标题渲染。
