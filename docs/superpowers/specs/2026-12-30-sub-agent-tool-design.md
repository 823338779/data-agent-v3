# 单节点专职 Workflow（上下文隔离探查）与主状态 Snapshot 关联设计文档

## 1. 背景与意图

当前普通对话由单个主 [`ReactAgent`](file:///e:/IdeaProjects/agent-root/agent/backend/runtime/src/main/java/com/dataagent/runtime/agent/ReactAgent.java) 在同一份 `AgentLoopState` 上下文中挂载全部工具执行。当用户提出复合问题或需要深入探查仓库模型、上游数据源与知识库口径时，多轮翻阅文件、检索文档和试探查询产生的大量中间过程都会堆积在主对话上下文中，挤占上下文窗口并干扰后续推理。

同时，系统已经具备成熟的平级 [`WorkflowRunner`](file:///e:/IdeaProjects/agent-root/agent/backend/runtime/src/main/java/com/dataagent/runtime/workflow/WorkflowRunner.java)、[`StartWorkflowTool`](file:///e:/IdeaProjects/agent-root/agent/backend/tool/src/main/java/com/dataagent/tool/workflow/StartWorkflowTool.java)（`startWorkFlow`）、单事务挂起恢复与前端 [`WorkflowCard.tsx`](file:///e:/IdeaProjects/agent-root/agent/frontend/src/WorkflowCard.tsx) 流程卡片渲染能力。所谓“在干净上下文中专注完成独立子任务、支持 `ask_user` 问询挂起、做完把结果回传主 Agent”，本质上就是**单节点的专职 Workflow**，系统中无需再引入第二套 `subAgent` 概念或第二个启动工具。

本次设计的目标：
1. **完全复用 `AbstractWorkflowDefinition` 与 `startWorkFlow` 工具**，新增专注只读探查的单节点 Workflow（仓库探查、数据与口径探查），前端直接渲染为单节点流程卡片；
2. **补齐主 `AgentLoopState` 对活动 `WorkflowSnapshot` ID 的全程关联**，以及单节点 Workflow 所需的纯净输入变量与专属系统提示词兼容。

---

## 2. 目标、非目标与反目标

### 目标
1. **零新增概念，完全复用 `Workflow` 体系**：不引入任何 `SubAgent` 类、枚举、模式或新工具名；所有专职上下文隔离任务均以单节点 `AbstractWorkflowDefinition` 注册进现有的 `startWorkFlow` 工具与 `WorkflowRunner`。
2. **主 `AgentLoopState` 全程关联 `WorkflowSnapshot` ID**：在 `WorkflowRunner.start` 创建出 `WorkflowSnapshot` 的第一时间（落库与执行节点前），立即将 `snapshot.instanceId()` 绑定回主 `AgentLoopState`（消除原先运行期间 `fromWorkflowInstanceId` 为 `null`、仅在暂停返回时才补填的缺口），并在工作流完成回填回执时清空。
3. **单节点 Workflow 兼容补齐**：
   - **单一纯净输入 `{request}`**：删除 `ChatRuntime.latestUserInput` 与 `WorkflowRunner.start` 中拼接外层最后一条 `userInput` 的兜底逻辑，全局统一 `Map.of("request", start.confirmedRequest())`，所有多节点与单节点 Workflow 共用唯一纯净的 `{request}`；
   - **节点独立 `systemPrompt`**：`ReactAgent` 支持为节点指定专属 `systemPrompt` 并筛选白名单工具集，避免主 Agent 的编排指令渗入子节点；
   - **前端标题自然映射**：为新增的单节点 Workflow 补充中文卡片标题与节点名称映射。
4. **首批内置两类单节点探查 Workflow**：
   - `repo-explorer`（仓库与模型探查）
   - `data-explorer`（数据与口径探查）

### 非目标
- 不新建任何数据库表或执行 Flyway DDL 迁移。
- 不修改现有 HTTP / SSE 事件结构、`PendingToolBatch` 快照 JSON 字段契约或 `dbt-modeling` 业务编排逻辑。
- 不对单节点 Workflow 施加区别于 `ReactAgent` 默认 100 轮的额外轮次限制。

### 反目标
- 不得在系统中新增平行的 `SubAgentTool`、`StartSubAgentResult`、`AWAITING_SUB_AGENT` 或独立前端卡片组件。
- 不得在 [`ToolBatchExecutor`](file:///e:/IdeaProjects/agent-root/agent/backend/runtime/src/main/java/com/dataagent/runtime/toolexecutor/ToolBatchExecutor.java) 内部嵌套递归调用子 `ReactAgent`。
- 不得允许任何 Workflow 子节点再次调用 `startWorkFlow` 或长期记忆写工具。

---

## 3. 约束

- **严格遵守仓库 `AGENTS.md` 编码规范**：
  - 禁止防御性编程，直白清楚表达业务目的和逻辑。
  - 禁止使用 `var` 声明 Java 变量。
  - 禁止内部类（Builder 除外），所有新增类（含测试桩）必须定义为独立文件中的顶层类型。
  - 纯数据类归属 `model` 模块，业务逻辑与工作流定义归属 `runtime` / `app` 模块。
- **契约 100% 兼容**：既有 [`ChatApiNamingContractTest`](file:///e:/IdeaProjects/agent-root/agent/backend/app/src/test/java/com/dataagent/app/api/ChatApiNamingContractTest.java)、[`ToolSchemaContractTest`](file:///e:/IdeaProjects/agent-root/agent/backend/tool/src/test/java/com/dataagent/tool/ToolSchemaContractTest.java)、[`PendingToolBatchCodecTest`](file:///e:/IdeaProjects/agent-root/agent/backend/persistence/src/test/java/com/dataagent/persistence/service/PendingToolBatchCodecTest.java) 保持原样通过。

---

## 4. 方案演进与最终选型

1. **平行 `SubAgentRunner` + 嵌套工具卡（未采纳）**：需要平行维护第二套运行器、挂起模式、快照格式和前端嵌套工具卡，与现有 Workflow 机制高度重复。
2. **新增 `sub_agent` 工具 + 底层适配单节点 Workflow（中间态，已进一步收敛）**：虽然复用了 `WorkflowRunner` 与 `WorkflowCard`，但仍在工具层、挂起模式与模型层保留了多余的 `SubAgent` 概念区分。
3. **彻底统一为单节点 Workflow + 复用 `startWorkFlow`（最终选定）**：
   - 工具入口、控制流交接（`StartWorkflowResult`）、挂起恢复（`AWAITING_WORKFLOW` + `WorkflowSnapshot`）、同轮连续多次调用（`ChatRunPersistenceService.bindWorkflowInstance` 已支持前序实例 `COMPLETED` 后绑定新实例）及前端 `WorkflowCard` 全部现成复用；
   - 仅需修复主状态 `snapshot.instanceId()` 的绑定时机，并补齐单节点所需的纯净输入变量、专属 `systemPrompt` 重载与卡片标题映射，改动极小、概念唯一。

---

## 5. 现有系统兼容性审查与详细设计

针对单节点 Workflow 全面复用现有底座，逐层核查后无需改动的部分与需补齐的 4 项兼容点如下：

### 5.1 现有底座已天然兼容的能力（零改动）
- **动态注册与 Schema 枚举**：[`ChatConfiguration`](file:///e:/IdeaProjects/agent-root/agent/backend/app/src/main/java/com/dataagent/app/config/ChatConfiguration.java) 自动收集所有 `List<AbstractWorkflowDefinition>` Bean 注入 `StartWorkflowTool` 与 `WorkflowRunner`。
- **内部 `ask_user` 跨轮挂起、恢复与跨 Run 回执归属**：单节点 `WorkflowAgentNode` 调用 `ask_user` 后的单事务落库（`WAITING` 实例 + `chat_checkpoint`）、选项展示、用户续答 `claim` 恢复以及完成后通过 `TOOL_ORIGIN_RUN` 回填原 Run 的 `startWorkFlow` 卡片状态均已完整支持。
- **同轮连续多次调用**：[`ChatRuntime.executeTurn`](file:///e:/IdeaProjects/agent-root/agent/backend/runtime/src/main/java/com/dataagent/runtime/agent/ChatRuntime.java) 的 `while (true)` 循环与 `ChatRunPersistenceService.bindWorkflowInstance` 已支持主 Agent 在同一轮内先调一次单节点探查 Workflow、拿到结果后再调下一个探查 Workflow 或 `dbt-modeling`，前端按 `instanceId` 依次渲染各自独立的流程卡片。
- **权限与拦截器隔离**：`ReactAgent.forNode` 已强制排除 `startWorkFlow` 与长期记忆写工具；[`DbtOdsStopInterceptor`](file:///e:/IdeaProjects/agent-root/agent/backend/app/src/main/java/com/dataagent/app/workflow/DbtOdsStopInterceptor.java) 已严格按 `DbtModelingWorkflow.NAME` 过滤，不会影响其他单节点 Workflow 的普通工具错误返回。

### 5.2 需要实施的 4 项兼容与状态关联改造

#### 5.2.1 主 `AgentLoopState` 进入 Workflow 即关联 `WorkflowSnapshot.instanceId()`
- **现状缺口**：[`ToolBatchExecutor`](file:///e:/IdeaProjects/agent-root/agent/backend/runtime/src/main/java/com/dataagent/runtime/toolexecutor/ToolBatchExecutor.java) 遇到 `StartWorkflowResult` 时写入 `PendingToolBatch.awaitingWorkflow(receipts, origin, null)`；整个 `WorkflowRunner.start` 运行期间，主 `chatState` 上的 `fromWorkflowInstanceId` 一直为 `null`，仅当工作流暂停返回 `ChatRuntime` 时才补写 ID。
- **设计调整**：
  1. 在 [`AgentLoopState`](file:///e:/IdeaProjects/agent-root/agent/backend/model/src/main/java/com/dataagent/model/agent/AgentLoopState.java) 增加直白的状态方法：
     - `public boolean inWorkflow()`：`pendingToolBatch != null && pendingToolBatch.isWorkflowPause()`
     - `public String activeWorkflowInstanceId()`：`pendingToolBatch != null && pendingToolBatch.isWorkflowPause() ? pendingToolBatch.fromWorkflowInstanceId() : null`
     - `public void bindWorkflowInstanceId(String workflowInstanceId)`：要求当前处于 `isWorkflowPause()`，原地将 `pendingToolBatch` 更新为 `pendingToolBatch.withWorkflowInstanceId(workflowInstanceId)`。
  2. [`WorkflowRunner.start`](file:///e:/IdeaProjects/agent-root/agent/backend/runtime/src/main/java/com/dataagent/runtime/workflow/WorkflowRunner.java) 签名更新为 `start(RunExecution runExecution, AgentLoopState chatState, StartWorkflowResult start)`（移除 `String userInput` 参数）：
     - 在 `WorkflowSnapshot snapshot = graph.start(...)` 生成快照的**第一时间**（调用 `store.startWorkflow` 和 `drive` 之前），立即执行 `chatState.bindWorkflowInstanceId(snapshot.instanceId())`；
     - `ChatRuntime.executeTurn` 移除暂停分支中事后补写 `withWorkflowInstanceId` 的冗余代码；工作流完成进入 `agent.resumeAfterWorkflow` -> `completeWorkflowCall` 时，`state.setPendingToolBatch(null)` 自动解除工作流状态与 `instanceId` 关联。

#### 5.2.2 `WorkflowRunner.start` 收口为唯一纯净输入 `{request}`
- **现状缺口**：`WorkflowRunner.start` 原先通过 `ChatRuntime.latestUserInput(chatState)` 截取最后一条用户消息硬拼进 `request`（`userInput + "\n已确认的对话上下文：" + start.confirmedRequest()`）。多轮对话中最后一条用户消息往往只是简短确认，而在复合问题拆解委派给单节点探查 Workflow 时，硬拼外层原文反而会把无关任务混入子上下文。
- **设计调整**：
  - 删除 `ChatRuntime.latestUserInput(AgentLoopState)` 方法及 `WorkflowRunner.start` 的 `userInput` 参数；
  - `WorkflowRunner.start` 全局统一初始化唯一输入变量 `Map.of("request", start.confirmedRequest())`，`DbtModelingWorkflow` 与所有新增单节点探查 Workflow 均统一读取 `{request}`；
  - [`StartWorkflowArguments`](file:///e:/IdeaProjects/agent-root/agent/backend/model/src/main/java/com/dataagent/model/workflow/StartWorkflowArguments.java) 的 `request` 参数描述调整为：`"交给目标工作流独立执行的完整任务指令、需求说明与已确认的必要上下文，至少包含一个非空白字符。"`

#### 5.2.3 `ReactAgent` 支持节点独立 `systemPrompt` 重载与重名防护
- **现状缺口**：`ReactAgent.forNodeWithTools(String name, Set<String> allowed)` 固定复用主 Agent 的 `systemPrompt`。主 Agent 补充委派指引后，子节点不应继承引导调用 `startWorkFlow` 的提示词，且专职探查节点需要各自聚焦的系统角色提示词。
- **设计调整**：
  - [`ReactAgent`](file:///e:/IdeaProjects/agent-root/agent/backend/runtime/src/main/java/com/dataagent/runtime/agent/ReactAgent.java) 新增三参重载 `public ReactAgent forNodeWithTools(String name, String nodeSystemPrompt, Set<String> allowed)`：底层仍基于 `forNode(name)` 强制过滤掉 `StartWorkflowTool.NAME` 与 `MemoryTool.isWrite(toolName)`，再按 `allowed` 白名单筛选工具并绑定专属 `nodeSystemPrompt`（原有双参 `forNodeWithTools(name, allowed)` 直接委派传入 `this.systemPrompt`，兼容既有调用）。
  - `WorkflowRunner` 构造器增加 `workflowName` 唯一性校验，防止多个 `AbstractWorkflowDefinition` 注册同名图。

#### 5.2.4 内置单节点探查 Workflow 与前端标题对齐
1. **输出回传机制**：`WorkflowRunner.drive` 在到达 `WorkflowGraph.END` 时读取 `(String) next.variables().get("result")` 作为 `startWorkFlow` 的工具回执返回主 Agent。因此单节点 Workflow 统一将 `addAgentNode` 的 `outputKey` 设为 `"result"` 并调用 `graph.showNodeOutput(nodeId, "result")`，即可同时在单节点卡片内展示 Markdown 结论并回传给主 Agent。
2. **新增两个单节点 `AbstractWorkflowDefinition` Bean**（位于 `com.dataagent.app.workflow` 包，独立顶层 `@Component` 类）：
   - **`RepoExplorationWorkflow`**：
     - `workflowName = "repo-explorer"`，`VERSION = 1`，单节点 ID `"explore"`；
     - 描述：`"在独立上下文中只读探查 dbt Git 仓库目录、模型 SQL、语义配置与当前会话草稿差异，定位目标资产与字段血缘并返回结论摘要（不修改或提交文件）。"`
     - 允许工具：`Set.of("git_list", "git_read", "git_search", "git_diff", "read_skill", "ask_user")`。
   - **`DataExplorationWorkflow`**：
     - `workflowName = "data-explorer"`，`VERSION = 1`，单节点 ID `"explore"`；
     - 描述：`"在独立上下文中探查上游数据源表结构与数据、查询指标平台已发布指标或数据集、检索知识库与长期记忆核实业务口径，并返回核实结论摘要。"`
     - 允许工具：`Set.of("ods_query", "query_metrics", "query_sql", "git_list", "git_read", "git_search", "search_knowledge", "memory_search", "read_skill", "current_time", "convert_time_zone", "ask_user")`（包含 `read_skill` 与只读 Git 工具以满足 `dbt-mql-query` 核对 YAML 语义定义与 `knowledge-retrieval` 规范的要求，排除所有写工具与 `run_python`）。
3. **主 Agent 提示词与前端卡片文案**：
   - [`ChatConfiguration`](file:///e:/IdeaProjects/agent-root/agent/backend/app/src/main/java/com/dataagent/app/config/ChatConfiguration.java) 主 `ReactAgent` `systemPrompt` 增加一行简明指引：遇到需要多步翻阅仓库代码或跨表/跨知识库核实数据口径的独立繁琐探查任务，可通过 `startWorkFlow` 启动对应探查流程在干净上下文中完成；涉及修改并审阅提交 dbt 模型时启动 `dbt-modeling`。
   - [`WorkflowCard.tsx`](file:///e:/IdeaProjects/agent-root/agent/frontend/src/WorkflowCard.tsx) 增加内置流程标题与单节点中文名映射（`repo-explorer` -> 卡片标题 `'仓库与模型探查'`、节点 `'探查仓库资产'`；`data-explorer` -> 卡片标题 `'数据与口径探查'`、节点 `'探查数据与口径'`）。

---

## 6. 留给实现阶段的细节

- `RepoExplorationWorkflow` 与 `DataExplorationWorkflow` 节点 `systemPrompt` 的具体提示词措辞打磨。
- 单元测试补齐：
  - `model`：`AgentLoopState` 的 `inWorkflow()`、`activeWorkflowInstanceId()`、`bindWorkflowInstanceId(...)` 状态流转单测；
  - `runtime`：`ChatRuntimeTest` 同步更新 `{request}` 直通断言，并覆盖 `WorkflowRunner.start` 执行期间主 `chatState` 已实时绑定 `snapshot.instanceId()`、完成后清空、单节点干净上下文执行、单节点内 `ask_user` 挂起与恢复、同轮连续启动多个单节点 Workflow，以及同名 Workflow 注册校验；
  - `app` & `frontend`：`ChatConfigurationBindingTest` 覆盖新增单节点 Workflow 自动注册进 `StartWorkflowTool`；前端单测覆盖单节点流程卡片标题与节点中文名渲染。
