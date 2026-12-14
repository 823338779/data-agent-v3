# Plan and Execute 设计方案

2026-12-14 · 方案 A 已选定 · 详细设计待评审

## 1. 目标与边界

用户希望主 Agent 先拆解复杂目标，再按计划执行。主 Agent 可以自己处理某一步，也可以调用工具、委派子 Agent 或启动业务 Workflow。执行中允许根据结果调整后续步骤。用户可以看到当前进度，回答问题后从原步骤继续。

一个典型请求是“先核对净销售额口径，再修改 dbt 模型，按我的审阅意见处理，最后列出待验证项”。用户在第二步可能多次修改要求。主 Agent 要记住第一步已完成，能够向用户说明当前在等哪次审阅，并按最新决定汇总实际交付物。

**已确认的选择**是由主 Agent 决定做什么和先后顺序，由运行时校验进度、暂停与结束条件。下文的工具名称、串行限制、存储和交互细节均为本次设计建议。

当前工程已具备 ReAct 循环、工具批次、Workflow 节点内的子 Agent、用户询问断点和 SSE 事件。需要补齐主计划状态、独立委派入口、计划结束校验和跨轮次的前端进度展示。建议改动集中在 `agent` 工程，`spring-ai-alibaba` 仅作为设计参考。

### 方案比较（Approaches）

| 方案 | 谁决定下一步 | 收益与代价 |
| --- | --- | --- |
| **A · 主 Agent 自主推进，运行时约束** | 主 Agent 在同一个 ReAct 循环里选步骤、执行、观察结果并更新清单 | 复用现有调用与恢复链路，适合根据业务反馈改计划。模型仍需判断任务是否真的完成 |
| B · 运行时逐项调度 | 调度器取出下一个 Todo，交由 Agent 执行，再决定是否切换 | 执行顺序更确定，需要额外维护调度游标、步骤交接和重排规则 |

选择 A 的理由是主 Agent 已经能连续调用工具并观察回执。加上结构化计划和结束校验即可保留这种决策方式，无需再引入一个调度循环。借鉴本地 Spring AI Alibaba 的 `TodoListInterceptor` 和 `WriteTodosTool` 全量更新清单的方式，在本工程现有运行时内实现。单独写入清单不会自动执行任务。

### 首版范围

- 主 Agent 自主识别复杂任务。提示词要求对明确要求“规划并执行”或有多项相互依赖交付物的请求先建计划。简单问答照常进行。用户只要方案时只交付方案。建计划本身无需新增一次用户审批。
- 一个会话最多一份执行中的计划，一次推进一个 Todo。可以多次委派、询问或调用 Workflow，调用串行。首版不做并行分支、后台调度、嵌套计划、用户直接编辑清单或任意位置的进程崩溃续跑。
- 禁止用 Todo 绕过业务审阅、凭据和工具权限，禁止把收到工具回执当作业务成功。运行时负责可验证的状态约束，模型负责需求理解和结果判断。未建计划时，系统无法仅凭用户自然语言保证所有复杂请求都先规划。

## 2. 一次任务如何推进

```text
用户提交目标
  主 Agent → write_todos    ① 核对口径（进行中）  ② 修改并审阅模型  ③ 列出验证项
           → delegate_agent 口径分析子 Agent 调用 ask_user，① 等待用户
用户答复   → 恢复原来的子 Agent，返回口径及依据
  主 Agent → write_todos    ① 完成  ② 进行中  ③ 待处理
           → startWorkFlow  dbt-modeling 生成草稿，② 等待审阅
用户要求修改 → 同一 Workflow 回到 draft，再次请求审阅，② 继续等待
用户保留草稿 → Workflow 返回“已保留草稿，未提交”
  主 Agent → write_todos    ② 完成并注明实际结果  ③ 进行中
           → 整理待验证项，write_todos 标记 ③ 完成 → 汇总草稿和未做的验证
```

这里第二步的目标是按审阅意见处理。如果目标明确写成“提交模型”，用户选择保留草稿后，原提交项应标为跳过并注明决定，依赖提交的步骤也要调整。两种情形下都不能宣称已经提交。

## 3. 主 Agent 如何控制计划

### 计划数据与工具

主对话 `AgentState.businessData["executionPlan"]` 保存执行计划。每次主模型调用前，把当前有效清单和执行规则放进本轮提示词，避免依赖历史消息或摘要还原计划。仅主 Agent 获得计划提示词和控制工具。`forNode` 共享基础提示词和工具来源，构造节点时必须明确排除这部分能力。

现有 `ReactAgent.react` 在进入循环前构造工具配置。建议保留本次访问的工具集合，每轮按最新计划状态缩小模型可见范围。未建计划时提供 `write_todos` 和原有工具，执行时再开放 `delegate_agent`，总结时关闭全部工具。执行前按本轮实际允许的工具校验，恢复旧批次仍按原断点记录的范围校验。

| 字段 | 所有者与约束 |
| --- | --- |
| `planId`、`originRunId` | 运行时首次接受计划时生成标识并记录创建它的 Run。答复会产生新 Run，计划标识保持不变 |
| `goal` | 主 Agent 提供的用户可见目标。一次计划内保持稳定，需求细化体现在步骤中 |
| `todos[]` | 有序数组。每项包含稳定的 `id`、可见的 `title`、`status` 和按需填写的 `note`。当前项由唯一进行中项确定 |
| `version`、计划 `status` | 运行时维护。每次公开状态变化递增版本，包括暂停和恢复。模型不能写入版本号或宣告整份计划完成 |
| `waitingRunId` | 只在等待时提供。指向生成当前待答检查点的 Run，用于区分不同轮次的同名工具调用 |

`write_todos` 首次接收 `{goal, todos}`，成功回执返回 `planId` 和 `version`。此后提交 `{planId, todos}`。每次都提交完整清单。主 Agent 为新项分配计划内唯一的短 ID，重排时保留 ID。服务端按 ID 比较前后状态，任一项非法就拒绝整个更新。一次写入可以同时结束当前项、调整后续项并选中下一项。

| Todo 状态 | 允许的变化 |
| --- | --- |
| `PENDING` 待处理 | 可调整顺序或描述，可选为当前项。取消时改为 `SKIPPED` 并给出原因 |
| `IN_PROGRESS` 进行中 | 可以保持、完成、跳过、阻塞，或说明原因退回待处理并切换到另一项 |
| `COMPLETED` 已完成 | 必须由当前项转入，`note` 记录产出或判断依据。结果和 ID 保留，返工另加新项 |
| `SKIPPED` 已跳过 | 保留原因和原项，界面单列，不计入已完成数 |
| `BLOCKED` 受阻 | 当前项确实无法继续时填写原因。仍有可做的工作时先重排，能通过用户补充解决时走 `ask_user` |

首次创建只有待处理项和一个进行中项。后续新增项只能待处理或直接被选为当前项。不得静默删除、覆盖历史结果、把待处理项直接改成完成或以清空数组结束计划。运行中必须恰有一个当前项。

### 回合规则

1. 在 [ReactAgent](../../../backend/runtime/src/main/java/com/dataagent/runtime/agent/ReactAgent.java) 的主循环保留“先恢复挂起批次，再请求模型”的顺序。普通工具回执、子 Agent 结论和 Workflow 结果都交回主 Agent 判断。主 Agent 自行推理即可完成的事项可直接在更新中写出结论。
2. `write_todos` 必须独占一次工具批次。计划内 `ask_user`、`delegate_agent`、`startWorkFlow` 也分别独占一次批次，使主 Agent 先看答复或执行结果再决定下一步。普通工具可按现有顺序成批执行。已有无计划调用和节点内批次保持原行为。
3. [ToolBatchExecutor](../../../backend/runtime/src/main/java/com/dataagent/runtime/toolexecutor/ToolBatchExecutor.java) 在第一项执行前检查整批。违反计划规则时，整批不产生业务副作用，按调用 ID 为每项返回拒绝原因。参数或状态错误保留上个有效版本，下一轮从该版本纠正。为 `ToolExecutionResult` 增加计划更新类型。工具负责校验参数，运行时负责比对状态、提交变更和产生回执。
4. 当所有项都已完成或已跳过，计划进入 `FINALIZING`。当前项标为受阻时也进入此状态，允许保留依赖它的待处理项。下一轮只生成总结，写明结果、跳过项及未完成事项。最终回复提交成功后，全部完成为 `COMPLETED`，有跳过为 `PARTIAL`，受阻为 `BLOCKED`，受阻优先。终态只保留在历史里，从主对话移除活动计划。
5. 有当前项时模型直接输出最终答复，运行时在追加助手消息之前丢弃这次无工具回复，向下一轮临时提示具体未结项及可用操作。纠正轮次计入现有单次访问 100 轮上限。在 [ModelStreamCaller](../../../backend/runtime/src/main/java/com/dataagent/runtime/agent/ModelStreamCaller.java) 发送 `TEXT_DELTA` 和缓存部分正文之前控制输出。执行中仅公开进度、实际工具事件和待答问题，工具调用消息保留调用信息，去掉引导正文，避免 `MODEL_COMPLETED` 和历史回放提前显示总结。普通对话和最终总结继续流式输出。

## 4. 子 Agent 和 Workflow 的分工

主 Agent 在当前 Todo 内决定调用对象。同一项可以先委派分析，再启动 Workflow，最终只由主 Agent 更新清单。

| 入口 | 使用场景 | 返回主 Agent 的内容 |
| --- | --- | --- |
| 普通工具或主 Agent 自行处理 | 直接查证、计算或整理 | 原始工具回执或本轮产出 |
| `delegate_agent(agent, task)` | 独立委派一项有明确边界的分析工作 | 子 Agent 最终结论、依据及未解决的问题 |
| `startWorkFlow(workflow, request)` | 需要固定节点、业务审批或提交规则的流程 | Workflow 既有最终结果，可能是保留草稿或提交失败 |

### 独立委派

工程当前已有 Workflow 节点内运行子 Agent 的能力，尚无可供主 Agent 单独调用的通用委派工具。建议新增仅在主计划执行中可用的 `delegate_agent`。首版注册一个只读的 `knowledge-analyst`，用于核对业务口径。输入为主 Agent 提供的任务和必要上下文，工具限当前账号可用的 `search_knowledge`、`ask_user`。禁止任意模型指定实现类、授权工具、递归委派或修改主计划。

复用 [WorkflowNodeContext.runAgent](../../../backend/runtime/src/main/java/com/dataagent/runtime/workflow/WorkflowNodeContext.java) 的独立消息、节点访问标识和恢复能力。内部注册一张 `START → 分析子 Agent → END` 的单节点图，产出写入 `result`。`delegate_agent` 根据已注册名称返回 `StartWorkflowResult`，沿用 [WorkflowRunner](../../../backend/runtime/src/main/java/com/dataagent/runtime/workflow/WorkflowRunner.java) 的持久化和暂停路径。子 Agent 只执行该次委派，无需启动 dbt 流程。

- [ChatConfiguration](../../../backend/app/src/main/java/com/dataagent/app/config/ChatConfiguration.java) 目前从同一批定义构造工具描述与运行图。内部图只注册给运行器，`startWorkFlow` 的可选名称仍限公开业务定义。内部图单独用委派任务初始化 `request`，避免当前 `WorkflowRunner.start` 把最近用户原文再次拼入子任务。
- [PendingToolBatch.verifyAgainst](../../../backend/model/src/main/java/com/dataagent/model/chat/PendingToolBatch.java) 当前只认可 `startWorkFlow` 作为有实例的暂停点。扩展为校验这两类父调用，恢复时核对实例、图名称及委派目标。继续支持已有断点。无实例时仍要求 `ask_user` 与问题调用 ID 对应。
- [ChatRunPersistenceService.bindWorkflowInstance](../../../backend/persistence/src/main/java/com/dataagent/persistence/service/ChatRunPersistenceService.java) 当前只允许绑定空值。一个 Run 内先后调用子 Agent 和 Workflow 会在第二次绑定时失败。保留同会话单活跃实例的唯一索引，在锁定当前 Run 的事务内，仅当原绑定为空或指向本账号、本会话、本 Run 已完成的实例时才可绑定下一实例。`chat_run.workflow_instance_id` 指向最近一次绑定，旧实例仍保留，恢复使用断点内的实例 ID。严禁覆盖运行中或待答的实例。

### 业务流程保持独立

[DbtModelingWorkflow](../../../backend/app/src/main/java/com/dataagent/app/workflow/DbtModelingWorkflow.java) 继续拥有 `spec → plan → draft → review`、返工、保留草稿和批准提交。节点数据中的 `plan` 是 dbt 开发计划文本，与主对话的 `executionPlan` 隔离。前端无需将内部节点复制为主 Todo。实际修改 dbt 物理模型或 MetricFlow 语义定义仍走 `dbt-modeling`，主 Agent 不得用直接提交代替审阅。

主 Agent 沿用现有 Git 工具范围和授权规则。`git_begin_edit`、`git_edit` 受原业务分工约束，`git_discard` 仅用于用户要求撤销的草稿。用户明确要求“先提交已有草稿，再核对指标”时，允许按 [GitCommitTool](../../../backend/tool/src/main/java/com/dataagent/tool/git/GitCommitTool.java) 的原有规则直接处理当前草稿或查询既有提交结果。模型生成的 Todo、子 Agent 建议和被保留的草稿均不能代替用户授权。本方案不新增依据自然语言判定授权的拦截器。

`WorkflowExecutionResult` 当前返回结果文本。主 Agent 根据实际结果更新 Todo，`TOOL_COMPLETED` 只表示已收到回执。`UNKNOWN` 继续走原流程查询原修改集，`REJECTED` 不得标为提交成功，`COMMITTED` 才能报告已提交。首版不承诺通过状态机验证模型对任意自然语言结果的理解。

## 5. 中断、恢复与失败

一次 HTTP 流对应一个 Run，一份计划可跨多个 Run。计划的等待状态由有效业务断点产生，不能由模型自行填写。等待期间保留原 `IN_PROGRESS` 项，前端把它显示为“等待你回答”。

| 中断来源 | 暂停时保存 | 用户回复后的第一个动作 |
| --- | --- | --- |
| 主 Agent 的 `ask_user` | 主对话的 `PendingToolBatch`、计划、已完成回执前缀 | 将答复作为原调用的结果，继续当前项 |
| `delegate_agent` 内的 `ask_user` | 主对话挂起委派调用，内部实例保存原节点、访问标识、子 Agent 消息和待答批次 | 先恢复原来的子 Agent，结束后给原委派调用写一次最终回执 |
| Workflow 节点的 `ask_user` 或审阅的 `askHuman` | 主对话挂起 `startWorkFlow`，实例保存节点与待答状态 | 把答复交回原节点，依照现有分支继续，允许再次暂停 |

具体顺序沿用 [PostgresConversationStore](../../../backend/app/src/main/java/com/dataagent/app/PostgresConversationStore.java) 和 [ChatRuntime](../../../backend/runtime/src/main/java/com/dataagent/runtime/agent/ChatRuntime.java)。

1. 节点发问时，已有实例先保存为 `WAITING`。主对话保存挂起批次及计划，`finishCompleted` 提交检查点和等待进度后，发送 `PLAN_UPDATED(WAITING_USER)`，随后发送带问题的 `COMPLETED`。此时仅本次 Run 结束，不给父调用写虚假成功回执。
2. 计划内答复提交 `{sessionId, message, feedback: {toolCallId, action, waitingRunId}}`，普通自由答复不传 `action`。`pendingQuestion.toolCallId` 匹配问题，`pendingToolCallId` 定位暂停中的父工具卡片。多次审阅时父调用可以不变，每次答复使用最新问题及其 `plan.waitingRunId`。
3. `begin` 按账号、会话和问题校验，复用现有锁和领取逻辑。模型可能跨轮复用 `ask_user` 调用 ID，计划内还须校验 `feedback.waitingRunId` 等于当前待答检查点的 Run ID。缺失或不匹配按过期答复处理，旧断点及无计划会话保持原协议。仅一次有效答复能领取断点。创建新 Run 后恢复同一 `planId`、Todo 和实例，先恢复挂起批次，跳过已完成前缀。如果子层仍待答就再次暂停，直到收到真实回执才继续决策。
4. 仅在有效断点已被本次答复领取时恢复执行计划。普通新请求不继承旧计划。主问题被领取后写入的备用快照、工作流失配时关闭断点的快照都要清除活动计划，供正常恢复的内存副本仍保留原计划。用户在等待时改变要求，先按当前问题的有效答复处理，再由主 Agent 调整后续步骤。

### 子流程里的需求变更

用户在返工时说“改用支付日期，最后不用列验证项”，前半句交给当前流程处理，后半句会影响主计划。现有父调用通常只收到流程的最终文本，可能漏掉这项决定。

建议将委派或 Workflow 期间已接受的用户答复按顺序暂存在主对话检查点里，包含问题、选中动作和答复原文。多次暂停时保留，父调用真正结束后随结果一起提供给主 Agent。主 Agent 先确认是否要调整剩余项，再开展后续工作。下一次成功更新清单后清除这些暂存内容。仅主对话使用，计划事件不携带答复全文。此机制不能抢占正在运行的节点，当前操作仍按业务流程允许的动作处理。

### 失败边界

工具返回可处理的错误时，由主 Agent 选择修正、重排、提问或报告受阻。Run 失败、取消、达到迭代上限或被服务重启标为中断时，保留最后已记录的进度并显示 `STOPPED` 和终止原因，不生成新的可续跑检查点。若领取的实例尚未推进且因工具范围变化被成功归还 `WAITING`，仍显示原问题、原 `waitingRunId` 及 `WAITING_USER`。已独立提交的 Workflow 不回滚，主 Agent 汇总失败后不得自动重启原流程或重发提交。

只有待答问题和主检查点均提交成功的暂停才承诺跨进程恢复。若实例已进入 `WAITING` 而主检查点未提交就崩溃，启动清理需将没有匹配主断点、且所属 Run 已异常终止的孤立实例标为中断，释放会话。此时保留已知结果，提示核实，禁止推测执行位置。

## 6. 进度持久化与前端协议

### 运行状态与历史展示

| 位置 | 内容与使用方式 |
| --- | --- |
| 主对话检查点 | 复用 [ChatCheckpointPersistenceService](../../../backend/persistence/src/main/java/com/dataagent/persistence/service/ChatCheckpointPersistenceService.java) 的 `businessDataJson` 和待答批次。恢复时显式把 `executionPlan` 从 JSON 转回计划对象。旧记录无此键时照常工作 |
| `workflow_instance` | 继续管理节点进度、子 Agent 现场、审阅和领取。主计划不复制这些内部数据 |
| `chat_run.execution_plan_json` | 建议通过一次迁移增加可空 JSONB 列，每个参与计划的 Run 保存一份最新公开进度。它服务于刷新和历史展示，不用于恢复执行 |

单靠主检查点无法展示执行中或失败 Run 的进度，因为它只在成功收尾时提交。单独保存公开进度可避免逐条解析模型对话或将每一次工具调用都做成恢复点。此方案增加一个字段，不新增计划表或轮询接口。

- 首次建计划及每次更新时，公开进度和成功的 `write_todos` 回执在同一事务写入。事务失败不发布新版本。其他业务工具完成时不自动更改 Todo。
- 领取答复时将同一计划以 `RUNNING` 写入新 Run。进入等待、成功收尾、归还断点或异常停止时，在相应事务更新进度。恢复时在该账号、会话、计划最后一个已记录版本上递增，含归还后重试的情形。进度事件只在提交后发送。发送失败不能触发工具重试。
- [ConversationViewMapper](../../../backend/app/src/main/java/com/dataagent/app/api/ConversationViewMapper.java) 按会话历史取各 `planId` 最新版本，放到创建计划的助手消息的可选 `plan` 字段，保留历史计划。等待问题仍由现有有效断点提供。实时展示和历史均隐藏 `write_todos` 控制卡片，保留实际执行工具、委派与业务流程卡片。

### 事件与界面

沿用 `POST /api/chat/stream`。增加非终止事件 `PLAN_UPDATED`，携带**完整公开快照**。在创建、切换、重排、等待、恢复、总结和终止时推送。`iteration` 仅表示本次 Run 的模型轮次。顶层 `status` 仍属于 Run，计划状态放在 `plan.status`。

```json
{
  "type": "PLAN_UPDATED",
  "sessionId": "session-1",
  "iteration": 6,
  "text": null,
  "tool": null,
  "status": null,
  "plan": {
    "planId": "plan-1",
    "originRunId": "run-1",
    "version": 5,
    "goal": "调整净销售额模型并列出验证项",
    "status": "WAITING_USER",
    "waitingRunId": "run-2",
    "todos": [
      {"id": "t1", "title": "核对净销售额口径", "status": "COMPLETED", "note": "已确认扣除退款"},
      {"id": "t2", "title": "修改并审阅模型", "status": "IN_PROGRESS"},
      {"id": "t3", "title": "列出验证项", "status": "PENDING"}
    ]
  }
}
```

- 前端按 `sessionId + planId` 更新同一份清单，只接收更高版本。首个事件到达时关联当前助手消息，续答时更新之前的卡片。[App.tsx](../../../frontend/src/App.tsx) 需要在会话级处理该事件，现有 `applyAgentEvent` 只更新正在流式输出的消息，无法更新前一轮已结束的消息。
- 断线不代表执行停止。重连或刷新时通过 `GET /api/conversations/{sessionId}` 读取最近已提交进度，按相同版本规则合并，不重发用户请求。首版不提供 SSE 断点补发。客户端仅在服务端确认终止后显示计划已停止。
- 界面展示目标、已完成数、总项数、跳过数和各项状态。动态改计划时重新计算，不推算百分比。上例显示“已完成 1/3，等待你审阅模型草稿”，用户在已有问题组件里作答。计划事件只展示可公开的标题、结果摘要及原因，不附带模型思考、原始业务数据或节点快照。
- [stream.ts](../../../frontend/src/stream.ts) 对事件类型做严格校验，需同时更新 `types.ts`、流解析、`conversation.ts`、`history.ts` 和消息展示。先部署能识别新事件的前端，再启用后端事件。空计划字段兼容旧历史。`COMPLETED` 或 `ERROR` 仍是流终止事件，客户端不得据此把全部 Todo 打勾。

## 7. 实现边界与验收

`model` 模块的 `com.dataagent.model.plan` 放计划与进度数据，沿用现有工具结果和事件模型的所属域。`tool` 负责参数和工具定义，`runtime` 负责状态转换、批次校验、结束判断和恢复，`app` 负责注册、事务编排与历史映射，`persistence` 负责迁移及读写。数据库实体仍在 `com.dataagent.persistence.entity`。新增 Java 类型遵循工程顶层类型与显式变量类型约定。

实现者可自行决定具体类名、提示词措辞、卡片样式和序列化实现。以下行为作为验收依据。

| 场景 | 可验证结果 |
| --- | --- |
| 简单问答、只写方案、已有无计划 Workflow | 无额外执行或审批。旧断点可恢复，既有工具及回复协议继续可用 |
| 主 Agent 自主执行 | 建计划后自己完成一项、调用普通工具完成一项，再委派分析。只有主 Agent 能更新清单，模型摘要后仍能看见完整计划 |
| 改计划及非法更新 | 调整顺序、插入和注明跳过原因均可见。双当前项、移除已完成项、直接完成待处理项、混合控制批次均被拒绝，业务工具执行次数为零 |
| 提前总结与受阻 | 有未结项时看不到被拒绝的正文，纠正有迭代上限。明确受阻时允许结束，保留未做事项和原因 |
| 三类提问及重复答复 | 用主 Agent、独立子 Agent、Workflow 节点和审阅分别触发暂停。重启后答复仍命中原步骤。重复答复不推进，已完成前缀执行一次，父调用最终回执一份 |
| 同名调用与跨层变更 | 连续两个问题复用调用 ID，重发上一个回答被拒绝。返工时追加“取消验证项”，再次暂停并恢复后主计划仍能将该项标为跳过 |
| 同一 Run 串行委派再启动 Workflow | 用真实 PostgreSQL 验证两个实例顺序完成，以及恢复子 Agent 后再启动 dbt。试图覆盖活跃实例失败，跨账号或跨会话不能领取 |
| 业务结果与父流程失败 | 审阅返工两次仍停留在原 Todo。保留草稿、拒绝提交、结果未知均不能报告提交成功。完成 Workflow 后主模型失败，原实例保持完成，提交不重放 |
| 草稿授权 | 明确要求提交已有草稿时保留原入口。计划新增“提交”项不能代替用户授权，委派的只读 Agent 看不到 Git 写工具 |
| 进度与历史 | 对比 SSE、页面刷新和跨 Run 历史。同一计划仅一张卡，旧事件不回退进度。取消、迭代超限、崩溃和归还待答实例均显示正确状态 |
