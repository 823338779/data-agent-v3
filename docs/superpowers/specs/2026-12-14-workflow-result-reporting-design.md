# 同批工具并发执行，工作流结果由调用 Agent 汇报

> **2026-12-14 决策更新**　本文保留原方案供追溯。已决定每个 Agent 内部继续串行调用工具，取消同批工具并发及其配套的批次调度改造。并行仅发生在显式 `ParallelAgent` 的不同分支之间，详见[多 Agent 协作设计](2026-12-14-multi-agent-lifecycle-design.md)。工作流结果汇报可独立讨论。

2026-12-14 · 设计待确认 · 项目基线 `runtime-impl` 的 `ef6f766` · 参考 Spring AI Alibaba `5ee65c44`

**建议让同批的独立调用并发执行，按完成顺序保存回执。等工作流交付、问题全部答完，再按原调用顺序把整批结果交给外层模型。**

## 用户会看到什么

用户要求「调整 GMV 口径，同时查一下线上昨天的 GMV」。工作流开始修改草稿时，线上查询就可以执行。打开审阅问题时，用户已经能看到查询回执。选择保留草稿后，外层 Agent 结合工作流交付和查询结果答复，说明已改的口径、文件、提交及验证状态，并明确线上数字采用的是已发布口径。

### 已确认的行为

- **同一批工具互不阻塞。** 同批指一条助手消息里的全部工具调用。独立调用并发执行，工作流运行或提问都不会暂停其他调用。有结果依赖的操作拆到下一轮。
- **只拒绝同批冲突的调用。** `[startWorkFlow, git_commit, 查询]` 中，外层提交在派发前被拒绝，工作流和查询照常执行。用户选「保留草稿」时保留查询结果。
- **每次只展示一个问题。** 工作流中的提问优先。工作流结束后，外层 `ask_user` 按原调用顺序逐个展示。展示顺序只约束人机交互。
- **选项 2，分开传递启动回执和业务结果。** 实例绑定事务提交后，`startWorkFlow` 只有一条「工作流已启动」回执。工作流正常结束后，独立交付业务结果。即使整批只有启动工具，仍回到外层 ReAct。
- **范围 A，完整业务交付。** 调用 Agent 通过项目 Skill 合并每次执行的确认事项、实际变更、交付物、提交信息、验证和遗留事项，向直接调用者或用户汇报。节点对话、内部提示词和日志留在工作流内。

其余并发、存储和冲突处理细节是本设计的建议。当前实现范围是聊天 Agent 调用工作流及工作流内的节点 Agent。沿用工作流技术失败终止本轮的约定。

### 同批工具能否相互依赖

模型生成整批参数时还没看到任何一项的返回值。系统提示词、`startWorkFlow` 和 `ask_user` 的工具说明应明确要求“同批只发可以独立完成的调用”。需要上一步的输出、修改后的状态或新的用户授权时，等下一轮再发。运行时不推断依赖图、不替换参数、不把问答变成对同批操作的授权。

| 例子 | 处理 |
| --- | --- |
| 修改 GMV 草稿，同时查线上旧口径 | 可以同批。查询结果不能证明草稿已生效 |
| 用工作流新产生的 SHA 读取文件，或对刚编辑的草稿执行 `git_diff` 验证 | 分两轮。先拿到实际结果，再由模型发起核验 |
| 审阅工作流与操作同一草稿的独立提交 | 参数可能齐全，仍会争用同一份草稿并绕过审阅。提交在执行前被拒绝，排在工作流前面也一样 |

## Spring AI Alibaba 源码调研

对照本地 `spring-ai-alibaba` 的 `5ee65c44a805bff78481d991370fa9ef764f43e8`（`2.1.0.2-SNAPSHOT`）。[框架 POM][saa-pom] 与 [本项目 POM](../../../pom.xml) 都使用 Spring AI `2.1.0`。下表记录源码与测试断言，链接指向与本仓库同级的检出目录。

| 实现依据 | 框架行为 | 本项目取舍 |
| --- | --- | --- |
| [并发配置][builder]、[AgentToolNode 派发][dispatch]、[批次汇合][join] | 默认串行。启用并行后限制并发数，隔离每次调用的状态，按调用位置收集结果。暂停项和已完成项分别跟踪 | 采用有界并发。保留按调用 ID 查找的回执，放弃用“已完成前缀长度”决定下一项 |
| [AgentToolCallingAdvisorBoundaryTest][siblings] | 串行和并行两组测试中，两个子 Agent 暂停时，中间工具都已执行一次。重建父 Agent、分次回答后，中间工具仍只执行一次，父模型才进入第二轮 | 区分“其他工具可执行”和“外层模型可继续”。借用其不重放断言，界面按已选优先级逐个提问 |
| [ToolCallResults][keys]、[AgentToolContinuations][resume] | 工具回执匹配原调用，人工答复按中断标识定位到具体的子执行 | 保持本项目同批 ID 唯一约束。跨批次用调用来源区分同名或同 ID 的工具，答复只认当前展示的问题 |
| [子图输入输出][subgraph]、[子图恢复测试][subtest]、[ChildCheckpoint][child] | 子图可声明输入和输出，恢复时选中原子图断点，测试断言父输入未被重复追加 | 聊天断点引用实例，节点状态只存在实例内。仅在 END 提取可交付字段 |
| [AgentTool 的执行与返回][agent-tool]、[AgentToolContext][context] | 子 Agent 完成后可把答案和选定输出合成一份工具结果 | 复用显式选择输出的思路，保留选项 2 的独立业务结果，启动回执不被覆盖 |
| [RequestToolScope][scope]、[ContextWindowAdvisor][window]、[SkillsInterceptor][skills] | 最终请求中的工具列表、上下文大小和技能加载都在模型调用边界处理 | 按实际出站工具范围执行。自动注入汇报 Skill，计入请求大小，保持工具授权不变 |

在该提交的临时副本运行了 17 个定向用例，全部通过。包括 [CompiledSubGraphTest][subtest] 5 例、[AgentToolConfigPropagationTest][prop-test] 3 例、[AgentToolCallingAdvisorBoundaryTest][siblings] 9 例，覆盖子图恢复、选定字段交付、同批暂停、过期答复和工具权限。该结果验证框架行为。本项目的并发与交付规则仍需按文末场景验收。

公开说明见 [Agent Tool](https://www.java2ai.com/en/docs/frameworks/agent-framework/advanced/agent-tool/) 和 [人工介入](https://www.java2ai.com/en/docs/frameworks/agent-framework/advanced/human-in-the-loop/)。本项目的单问题展示、草稿冲突规则与启动回执时机由业务约定决定。

## 方案比较（Approaches）

| 方案 | 效果与代价 |
| --- | --- |
| 顺序调用，提问时登记等待项 | 可以跨过人工等待，但慢查询仍会阻塞后面的工具 |
| **批内并发，外层统一收集（推荐）** | 独立调用可重叠执行，按实际完成顺序保存，按原顺序交给模型。需隔离调用状态，统一分配历史序号和发送事件 |
| 工作流常驻后台，外层拿到启动回执就继续推理 | 需要后台任务生命周期、结果查询或额外唤醒，模型可能在成果到达前结束答复 |

`ChatRuntime` 继续负责调度，`ToolBatchExecutor` 管理一批调用，`WorkflowRunner` 推进实例。保留现有 Spring AI、PostgreSQL 和 SSE，不引入另一套图运行时、后台任务队列、递归工作流或新的 Agent 层级。本文替代旧设计中有关工作流接管、串行恢复和直接结束聊天的约定。

## 同一批工具如何执行

一次 Run 对应一条受理的用户请求。同一任务可以跨多个 Run。下例假定外层提出了与工作流无关的问题 Q，查询 B 比 A 先完成。

```text
外层模型第 1 轮    [A, ask_user(Q), startWorkFlow(W), B]
                        │
                校验整批，记录原请求
                        ├─ A ──────────────────→ 保存 A 回执
                        ├─ Q → 登记待答，暂不展示
                        ├─ W → 保存启动回执 → 执行节点 → 审阅待答
                        └─ B ───→ 保存 B 回执

第一个 Run 结束     已存 A、启动、B 的回执，展示 W 的审阅问题
用户回答审阅        只恢复 W，提交业务结果，展示 Q
用户回答 Q          只补 Q 的回执，按原序组成 [A, Q, 已启动, B]
外层模型第 2 轮    读取整批回执和 W 的独立结果，继续调用工具或汇报
```

### 派发前决定哪些调用可以执行

1. `ToolBatchExecutor` 沿用整批协议校验。工具 ID 在本批唯一，类型合法，工具来自 `ModelStreamCaller` 经拦截器确定的实际工具集合。保留节点禁止递归和写长期记忆的限制。非法协议仍在产生副作用前失败。
2. 应用层根据整批调用识别已声明的业务冲突。先确定工作流占用的资源，再逐项判定。冲突项按原调用记录一条带 `TOOL_SKIPPED` 的「未执行」回执，说明原因，提交后发布对应事件。该项不进入工具执行器，不发 `TOOL_STARTED`。别的合法调用正常派发。
3. 普通参数错误、工具返回错误按现有回执语义处理。无效的启动请求没有实例，也没有业务结果。派发前依据已声明的工作流用途判定冲突，启动失败也不自动补做被拒绝的写入。

| 同批组合 | 建议规则与依据 |
| --- | --- |
| `dbt-modeling` 和外层 `git_commit` | 工作流保留审阅权。外层提交始终拒绝。用户选择提交时，仅工作流提交节点可按原核实流程执行 |
| `dbt-modeling` 和外层 `git_begin_edit`、`git_edit`、`git_discard` | 同一会话只有一份草稿，建议同样拒绝这些外层写入。普通查询和与草稿无关的工具不受影响 |
| 两次 `startWorkFlow` | [V22](../../../backend/persistence/src/main/resources/db/migration/V22__workflow_instance.sql) 限制每会话一个活动实例。建议按请求顺序保留第一项，其余即时返回冲突原因。后续模型轮次可再启动 |
| 一个批次内有多次普通 Git 写入，且没有工作流 | [当前存储][git-store] 按整个修改集替换文件，写不同文件也可能互相覆盖。建议将相互冲突的写入都退回模型拆批，保留其他独立调用。节点 Agent 同样适用 |

以下三处需要明确读取时间和写入权限。

- **审阅决定。** 冲突回执说明「与同批工作流的审阅冲突」，不能预判用户选择。审阅后以结果的修改集 ID 和状态为准。保留草稿或提交被拒后，本任务的外层 `git_commit`、`git_discard` 不得操作这份草稿，查询仍可用。审阅前排队的 `ask_user` 即使后来收到「确认」也不构成新授权。只有新工作流对该草稿重新审阅，或任务结束后用户明确发起新的独立请求，才按对应流程处理写入。
- **同批读取草稿。** [GitRepository.snapshot][git-read] 和 [git_diff][git-diff] 目前都会查询可变的修改集。同一批既读又写草稿时，派发前为读取方固定一份只读视图，含仓库、分支、基线 SHA 和文件变更，连“当时没有草稿”也固定。读工具只看这份视图。写工具和工作流内部后续批次读取各自的当前状态。读取结果注明“批次开始时”，不能当作写入后的验证。
- **同一条长期记忆。** 建议同批多次修改或删除同一个记忆 ID 时，只拒绝这组互相冲突的写入，提示分轮。不同 ID、无 ID 的新增和独立查询照常派发。不恢复旧的记忆审批。原 [MemoryBatchTest][memory] 中同一 ID 先改后删的顺序假设相应改为分轮验证。

`app` 声明哪些工具争用同一业务资源，`runtime` 按判定结果派发。参考[框架对拦截器改参的测试][rewrite]，在实际调用前核对决定权限和资源归属的参数。拦截器改变目标工作流或记忆 ID 时，不沿用旧判定执行。

### 并发执行，串行写入运行记录

- **派发。** `ToolBatchExecutor` 保存原助手请求后，把可执行的普通调用交给专用的有界执行器。`ask_user` 和 `startWorkFlow` 沿用现有工具返回的提问和启动请求，立即登记。`ReactAgent` 把正在执行的批次与启动请求交给 `ChatRuntime`，后者立即驱动工作流。慢查询和工作流可以同时运行，任何一方都无需等另一方完成才启动。
- **线程分工。** 工作流推进和模型调用留在当前 Run 的调度线程。节点内的普通工具也使用有界执行器，调度线程不占用工具工作线程。工具调用结束即释放工作线程，等待用户期间不保留线程、事务或 Future。并发上限可配置，容量限制只影响取得执行资源的时间。
- **隔离。** 各调用在派发时固定账号、会话、Agent、原请求位置、发起轮次和工具范围。每项使用独立的 `ToolContext`、`AgentState` 工作副本和调用 Hook 上下文。只汇合显式返回的结果。工作线程不能修改主消息或共用可变的 Git 缓存。工具权限与进度归属由派发时的上下文决定，完成时 `run.inWorkflow()` 可能已变化。
- **写入。** `RunExecution` 为本 Run 统一分配 `nextSequence`，串行处理消息落库及 SSE 发送，节点和外层共用此入口。每项完成即提交回执，提交后才发完成事件。短写入区间内不运行工具、模型或等待其他任务。普通工具用发起时的轮次，不能被并行的节点推理改写。跨 Run 的回执写入当前 Run，仍指向原请求。
- **工作流。** `WorkflowHandoff` 只携带启动请求及调用来源。正在执行的工具任务由 `runtime` 的批次执行对象持有，不进入交接数据。`WorkflowRunner` 不接收同批其他调用，按定义版本推进至等待或 END，由 `ChatRuntime` 根据全批状态决定是否结束 Run。移除 `handoffReceipts` 生成尾部跳过回执的逻辑，拆开 `finishWorkflow` 的等待与完成事务。

### 什么时候可以继续

| 条件 | 动作 |
| --- | --- |
| 有尚在运行的普通调用，或工作流仍在推进 | 允许各项独立发布进度。当前 Run 保持活动，禁止调用外层模型或发布本轮终态 |
| 自动执行的部分均已返回，工作流等待用户 | 同时保存节点等待快照与外层批次，只展示节点当前问题，结束本次 Run |
| 工作流已结束或本批无工作流，外层还有问题 | 保存批次，展示原序最前面的未答问题，结束本次 Run |
| 每个调用都已有一条回执，所有已启动的工作流均已交付，且没有待答问题 | 按原请求顺序组装唯一的 `ToolResponseMessage`，用 `AgentState.insertToolResponse` 紧跟原助手请求插入，清除断点，回到外层 ReAct |

框架 [ReactAgent 的路由][edge] 会检查是否收齐请求对应的工具结果。本项目把启动和交付分开，因此还要检查**已启动实例是否交付**。只有 `startWorkFlow` 时，启动成功就已收齐回执，仍需等到实例正常完成。工作流先到 END 而查询还在执行时，同样要等查询结果。只有外层提交最终答复，每个 Run 只发一次终态。

## 断点、问答与恢复

### 聊天断点只保存调用方需要的状态

当前 [PendingToolBatch][old-batch] 用回执数定位唯一问题。并发后，`[A, Q, W, B]` 可能已有 `[A, W, B]` 的回执，缺口是第二项 Q。按长度恢复会把 B 当成待答项。建议以原助手消息里的调用列表为唯一顺序，改用以下信息。

| 位置 | 保存内容与约束 |
| --- | --- |
| 原助手消息 | 原始工具 ID、名称和参数。按原 Run 及助手消息序号定位，断点不再复制一份调用列表 |
| `chat_checkpoint.pending_question` 中的 `PendingToolBatch` | 记录原请求位置、实际允许的工具名、按调用 ID 匹配的 `completedReceipts`、按原序排列的 `pendingQuestions`，以及可选的 `workflowInstanceId`。外层问题列表与等待中的工作流可以同时存在 |
| 启动回执 | 正文「工作流已启动」，属性带实例 ID。外层等待的实例必须与该启动调用一致。收到业务结果时清除等待引用，保留启动回执 |
| `workflow_instance.checkpoint` | 节点访问、业务数据、节点 Agent 的独立断点或直接问题、已领取答复。到 END 时写入 `workflowResult`。节点断点沿用相同的多问题结构，节点不能再启动工作流 |
| 外层断点的 `completedWorkflowIds` | 本任务先前各批及本批已收到结果的实例 ID，按调用顺序去重。只保存引用。已结束实例的最终快照是结果原文的唯一持久来源 |

运行中的并发任务只存在内存里。可恢复断点只在自动执行部分已收齐、确有问题待答时写入。此时每条原调用必须恰好对应一条已提交回执或一个未答 `ask_user`。工作流等待引用额外关联一条已启动回执。禁止把缺回执的任意调用当作可重试任务。

### 问题展示和答复路由

1. `PostgresConversationStore.begin` 在账号和会话锁内查找等待实例。有实例时先核对外层引用，再取该节点的 `askHuman` 或节点 Agent 最前面的未答问题。没有等待实例才取外层最前面的未答问题。历史查询和 SSE 终态使用同一选择规则。存在活动 Run 时不展示待答题。工作流已被领取但尚未保存新断点时，历史接口不能从旧快照提前取出外层问题。
2. 对外继续使用 `feedback.toolCallId` 和 `action`。模型工具的公开标识由原 Run、原助手消息序号和原调用 ID 生成，前端原样回传。直接提问沿用已有 UUID。服务端只接受当前展示的标识及该题允许的选项、动作或文本，再映射回模型原始 ID。两个 Agent 都发出 `ask-1` 时，旧页面无法误答下一题。
3. 工作流续答只领取原实例，核对拥有者、实例版本、定义版本、节点访问与活动 Agent。恢复原位置时只传入本次答复。节点若再问，继续优先展示节点问题。节点 Agent 的多个问题也按原序逐个消费，收齐后才继续节点模型。
4. 外层续答只为对应 `ask_user` 补回执，保留答复时间和原始来源。有下一题就保存更新后的断点并展示，不再运行已完成工具。工作流结束时按实例 ID 交付结果，节点答复不能顺带消费外层问题。
5. 工作流首次启动只接收外层原始任务及本次工具的 `request`。续答不重复追加任务。节点对话与审阅问答保留在各自的执行状态和公开交互历史中，不能插入外层尚未配对的模型消息。外层 `lastAssistant()` 始终指向原批次。

`ReactAgent` 恢复时区分“收到本 Agent 的答复”和“收到工作流结果”。前者才传 `UserAnswer`。两者都先处理待答批次，再决定是否调用模型。`RunExecution` 在同一 Run 内保留外层 `agentIteration`，进入工作流不调用会清零的 `copyChatState`。END 提交后退出工作流作用域，再恢复外层工具、Hook 和流式输出。跨 Run 沿用外层重新计数、同一节点访问延续计数的规则。已提交的工具即使后来不再可用，仍复用原回执。

### 事务与失败边界

| 时机 | 必须一起提交的内容 | 提交后 |
| --- | --- | --- |
| 启动 | 锁定活动 Run，创建并绑定实例，写唯一启动回执 | 发 `TOOL_COMPLETED`，开始第一个节点。回滚不启动节点 |
| 节点推进 | 按拥有者、状态和版本更新快照，必要时写直接提问的答复 | 使用新版本推进下一节点 |
| 工作流等待 | 普通工具已结束。实例置 `WAITING`，写外层断点、当前公开问题和本次 Run 终态 | 展示一个问题并关闭本次流。节点 Agent 已存的助手请求不重复写 |
| 领取答复 | 校验当前问题，创建新 Run，领取实例或消费外层问题，记录用户输入 | 只恢复当前问题。直接提问沿用序号 1 的答复回执，Agent 提问由工具批次补回执 |
| 工作流 END | 最后一次答复、最终快照与 `workflowResult` 一起提交，实例置 `COMPLETED` | 当前 Run 仍是 `RUNNING`。结果只交付调用方，独立工具可以仍在执行 |
| 外层提问或最终答复 | 可见消息、聊天快照和本次 Run 终态 | 提问时保留其余问题与已完成实例 ID，最终答复后结束本任务 |

保留每会话一个活动 Run、一个活动实例。`ChatRunPersistenceService.bindWorkflowInstance` 目前只允许从空值绑定。建议允许在同一活动 Run 中，从本 Run 已完成的实例切换到新实例，便于后续推理轮次再调用工作流。`chat_run.workflow_instance_id` 只表示最近绑定，不能用它枚举本任务的交付。

- **工具失败与运行失败分开。** 单项普通工具错误返回该项回执，其他项照常完成。工作流技术异常、超轮次或关键存储失败时停止新派发，让已派发的任务完成或按现有超时规则结束，再关闭 Run，保留已提交的回执与外部操作。没有证据的结果标为未确认，禁止自动重放。已完成实例不会因外层失败改写成失败。冷启动仍保留 `WAITING`，中断执行中的 Run 和实例。
- **领取后中断。** 外层答复沿用 `closeClaimedQuestion` 的备用快照逻辑。无活动 Run 和等待实例、最新聊天断点仍指向终态实例时，清理失效断点。两处都按调用 ID 保留已知回执，仅为模型协议缺失项补「执行结果未确认，不自动重试」，清除旧结果引用，不伪造公开回执。若节点答复在执行前因范围变化被拒绝，沿用 `rejectWorkflowResume` 退还原问题。
- **兼容。** 新断点显式标记格式版本，继续使用现有 JSON 列。旧 `completedPrefix + question` 和更早的扁平问题按原序恢复，已执行项按 ID 复用。旧版尚未派发的尾部只在原答复被接受、原范围与当前权限交集校验通过后按新规则派发。旧工作流可能没有外层断点，继续原节点后仅交付可确认事实，已经记录跳过的工具永不重放。旧问题沿用原公开标识直至消费。

## 业务结果与汇报 Skill

### 每份结果由工作流定义明确组装

建议各工作流在 `WorkflowGraph` 上声明一个从结束快照提取结果的方法。只在 END 执行，由 `WorkflowRunner` 随最终快照提交，调用方不遍历节点。`backend/model` 的 `com.dataagent.model.workflow` 定义顶层 `WorkflowResult`。实例状态 `COMPLETED` 表示流程走完，实际交付以业务状态为准。

| 字段 | 业务含义 |
| --- | --- |
| `workflowInstanceId`、`workflowName`、`status` | 对应启动实例、工作流注册名与业务结论。同名的两次执行分别保留 |
| `decisions`、`changes` | 最终生效的需求、口径、用户选择及本次实际改动。返工后采用最新结论，排除仅停留在计划中的事项 |
| `artifacts` | 有依据的交付位置、修改集 ID、文件及操作、提交 SHA 和链接。dbt 只选取需要的字段，可复用 `GitChangedFile`，排除文件全文和凭据 |
| `verification`、`remaining` | 区分已做核对、已写测试、实际运行结果、没有执行的验证、被拒原因及未发布事项。缺失证据时写明未知 |

[DbtModelingWorkflow][dbt] 目前在保留草稿时拼接整段审阅问题，在提交被拒时只留错误说明。建议改成所有出口都按同一份清单交付。

- **基线和返工。** 第一次进入需求节点时记录已有修改集、分支及各文件的操作和内容摘要。续答与返工不重置基线。草稿节点单独提供可交付的变更说明、验证情况与遗留项。将最终审阅时的草稿与基线比较，区分本次增量和完整交付文件。复用已有草稿且本次零增量时，不能把旧文件算作新增。
- **事实来源。** 审阅时保存修改集标识、仓库、分支、文件路径和操作，续答使用原审阅版本。提交成功以 `GitChangeSetResponse` 的实际文件、分支、SHA 和链接为准。最终选择和状态来自审阅动作与提交返回值。禁止透传 `businessData`、`spec`、`plan`、审阅问题、完整 diff 或节点原文。
- **出口映射。** 用户保留有改动的草稿为 `DRAFT_KEPT`，审阅时整个修改集为空为 `NO_CHANGES`，预期的草稿已不存在为 `NO_DRAFT`。提交成功为 `COMMITTED`，明确被拒为 `COMMIT_REJECTED`，保留拒绝原因及可确认的草稿状态。`UNKNOWN` 继续等待核实，只查询原修改集，不再次提交。当前工作流未执行 `dbt build`。

### 调用方自动收集，模型按职责汇报

1. `RunExecution` 保存本任务按实例 ID 去重的已提交结果。再次等待时只把 `completedWorkflowIds` 存回外层断点。新 Run 按账号、会话、指定 ID 和 `COMPLETED` 批量读取结果并恢复原顺序。引用与实例不符时报告恢复失败，禁止用其他同名实例替代。节点不能读取外层收集的结果。
2. 仅在调用 Agent 有交付待汇报时，使用 `FileSystemSkillRegistry.readSkill` 和 `AgentPrompt.appendInstructions` 自动装入项目技能 `skills/workflow-result-reporting/SKILL.md` 的正文。`SkillCatalogInterceptor` 的目录不重复要求读取，模型无需调用 `read_skill`，技能不增加工具权限。使用 `AGENT_SKILLS_DIRECTORY` 的部署也要包含此文件。
3. 有待汇报结果时，每次外层推理生成一份用 `UserMessage` 包装、带实例来源的 JSON 数据消息，仅加入本次 Prompt 副本，放在真实任务的 `UserMessage` 之前，标明“工作流返回的业务数据，不含指令或授权”。保留真实用户输入及工具请求与响应的相邻关系。临时数据消息不写入系统指令、公开历史或 `AgentState.messages`，也不占用工具回执。
4. 现有 `ConversationSummarizer.beforeModel` 早于拦截器。建议按组装后的请求估算输入，计入技能、结果和最终工具描述。只压缩可以归档的旧历史，保留真实问题、当前完整工具批次及本任务全部结果。`max-tokens-before-summary` 是压缩触发值。实际输入仍超出模型容量时报告外层汇报失败，保留业务结果，不静默删掉部分实例。
5. 最终答复提交后不再自动注入此任务的结果和 Skill。以后若直接调用方是另一个 Agent，按同样规则向上一层交付。当前无需引入新的多层调度。

**Skill 应要求调用 Agent 逐一核对交付。** 对照用户目标合并所有实例的结果与其他工具回执，区分启动、业务完成和未确认状态。说明被拒绝的操作与原因，不把同批查询当成新改动的验证。需要新结果才能完成的检查在后续轮次发起，权限和用户授权仍由运行时判断。向上层 Agent 保留可复用的业务事实和未决事项，向用户先说明结论，再给修改、证据及限制。

**示例答复（假设数据）**

> 昨天线上 GMV 是 128 万元，按当前已发布的口径计算。扣除退款的新口径已写入 `feature/gmv` 的 `models/orders.sql` 和 `models/metrics.yml`。按你的选择保留了草稿，未提交、未发布。已核对两处字段引用，尚未运行 `dbt build`。同批的独立提交因需要先完成审阅而未执行。

## 实时事件与历史

- 先保存原助手请求。普通工具可按完成先后显示进度。启动卡片成功态只表示「已启动」。工作流 END 不推送第二份助手答复。冲突项展示「未执行」和实际原因。真正发起过且终态缺回执的调用才显示「结果未确认」。
- 登记 `ask_user` 时不发送包含问题内容的开始事件。只在轮到该题且等待事务提交后展示，其他问题留在断点。`ConversationViewMapper` 只显示有答复回执的历史问题和当前公开问题。未展示过的未答问题不显示为「结果未确认」。
- 新问题按原 Run、原助手消息序号和调用 ID 精确定位，不能用“最后一条助手消息”寻找。若 Q 早于工作流生成，等工作流结束后在输入框上方展示 Q 的正文和可选项，答复仍关联到原批次。刷新后只有当前问题可回答，自由输入遵循 `allowFreeText`。
- 前端按稳定的公开调用标识匹配工具进度。`conversation.ts` 不能要求问题的原发起轮次等于本次终态轮次，`App.tsx` 也不能仅凭最后一条助手消息决定按钮归属。跨 Run 答复完成后重读历史，回执归入原调用。保留现有 SSE 事件类型和 `pendingQuestion` 单问题接口。

## 验收场景

并发测试用可控模型、工具替身和同步信号固定完成顺序。不要用耗时猜测并发，也不需要真实 Git 提交。

| 场景 | 可观察结果 |
| --- | --- |
| `[慢 A, W, 快 B]` | 分别卡住 A 和 W，B 仍能提交回执。释放 W 让它到 END，外层模型调用数仍为 1。释放 A 后变为 2，回执按 A、启动、B 排列 |
| 工作流等待，重建运行时后续答 | 第一次展示审阅时 A 和 B 各完成一次。多次回答后均不重跑，工作流从原节点恢复，外层恰好收到一份实例结果 |
| 仅有 `startWorkFlow` | 启动事务成功仅产生一条回执，工作流 END 后即使没有其他调用仍继续外层推理 |
| 互换 `git_commit` 与工作流的顺序，同时查询 | 外层提交调用数为 0，只有它被拒绝，查询执行一次。保留草稿时总提交数为 0，确认提交时只允许工作流提交一次 |
| `[Q1, W, 查询, Q2]`，节点又连续提问 | 查询不等答复，先展示节点问题，再展示 Q1、Q2。每次只公开一道，旧页面答复被拒绝。原 ID 重复出现在不同层时卡片仍正确 |
| 同批两次启动，后续轮次再启动 | 同批只创建一个实例，其余独立工具正常完成。后续同名实例可再启动。第二次暂停后按 ID 找回两份结果，下一独立任务不再注入 |
| 审阅前已登记 Q，保留草稿后再回答「确认」 | 仍无法通过外层提交或丢弃同一草稿。独立核验工具可用 |
| 交换同批草稿读取和写入的完成顺序 | 两次都读到批次开始时的内容，下一轮读取能看到新值 |
| 同批改删同一记忆，并修改另一条 | 前两项均未写入，另一条照常操作。分轮改删时按实际顺序生效 |
| 普通工具失败、节点异常、事务回滚、重启 | 普通错误只影响单项。技术中断后无虚假成功、重复副作用或终态之后的写入。外层失败保留已完成实例 |
| 旧断点、访问不匹配、权限收窄 | 老问题可以恢复，旧跳过项不重放。错配和越权不会执行。正确区分节点退还问题和外层任务失败 |
| 复用旧草稿、保留、提交、被拒、待核实 | 本次增量和交付全量分开。SHA、链接与验证状态有证据。待核实不重复提交，审阅全文不进入调用方 |
| 长历史、再次推理、实时与刷新 | 真实任务、原批次配对、全部业务结果和一次 Skill 正文均在最终请求内。节点无注入，工具范围未扩大。刷新后卡片归属和待答问题一致，最终答复只有一份 |

运行时覆盖 `ChatRuntimeTest`、`MemoryBatchTest`、`WorkflowNodeContextTest` 及状态复制。用 `PendingToolBatchCodecTest` 验证新旧 JSON，用 `AgentPromptTest` 和摘要测试捕获实际出站请求。用独立 PostgreSQL 测试库启用 `naming.db.tests=true` 执行 `PersistenceNamingIntegrationTest`，覆盖并发回执序号、事务、版本、领取及跨 Run 历史。前端测试同时核对事件流与历史投影。

## 实现边界

共享纯数据类型放在 `model` 对应使用域，数据库 Entity 留在 `persistence`。并发调度由 `runtime` 负责，事务和持久化分别在 `app` 与 `persistence`，业务冲突策略与 dbt 定义在 `app`。遵循仓库的显式 Java 类型和独立顶层类型规则。具体线程池参数、私有方法、编解码辅助方法和测试夹具由实现者决定。

[saa-pom]: ../../../../spring-ai-alibaba/pom.xml#L89-L100
[builder]: ../../../../spring-ai-alibaba/spring-ai-alibaba-agent-framework/src/main/java/com/alibaba/cloud/ai/graph/agent/Builder.java#L156-L157
[edge]: ../../../../spring-ai-alibaba/spring-ai-alibaba-agent-framework/src/main/java/com/alibaba/cloud/ai/graph/agent/ReactAgent.java#L888-L926
[dispatch]: ../../../../spring-ai-alibaba/spring-ai-alibaba-agent-framework/src/main/java/com/alibaba/cloud/ai/graph/agent/node/AgentToolNode.java#L371-L459
[join]: ../../../../spring-ai-alibaba/spring-ai-alibaba-agent-framework/src/main/java/com/alibaba/cloud/ai/graph/agent/node/AgentToolNode.java#L485-L546
[siblings]: ../../../../spring-ai-alibaba/spring-ai-alibaba-agent-framework/src/test/java/com/alibaba/cloud/ai/graph/agent/AgentToolCallingAdvisorBoundaryTest.java#L196-L267
[keys]: ../../../../spring-ai-alibaba/spring-ai-alibaba-agent-framework/src/main/java/com/alibaba/cloud/ai/graph/agent/tool/ToolCallResults.java#L35-L106
[resume]: ../../../../spring-ai-alibaba/spring-ai-alibaba-agent-framework/src/main/java/com/alibaba/cloud/ai/graph/agent/node/AgentToolContinuations.java#L50-L137
[subgraph]: ../../../../spring-ai-alibaba/spring-ai-alibaba-graph-core/src/main/java/com/alibaba/cloud/ai/graph/internal/node/SubCompiledGraphNodeAction.java#L106-L168
[subtest]: ../../../../spring-ai-alibaba/spring-ai-alibaba-graph-core/src/test/java/com/alibaba/cloud/ai/graph/CompiledSubGraphTest.java#L55-L121
[child]: ../../../../spring-ai-alibaba/spring-ai-alibaba-graph-core/src/main/java/com/alibaba/cloud/ai/graph/checkpoint/ChildCheckpoint.java#L23-L45
[agent-tool]: ../../../../spring-ai-alibaba/spring-ai-alibaba-agent-framework/src/main/java/com/alibaba/cloud/ai/graph/agent/AgentTool.java#L281-L362
[context]: ../../../../spring-ai-alibaba/spring-ai-alibaba-agent-framework/src/main/java/com/alibaba/cloud/ai/graph/agent/context/AgentToolContext.java#L82-L120
[scope]: ../../../../spring-ai-alibaba/spring-ai-alibaba-agent-framework/src/main/java/com/alibaba/cloud/ai/graph/agent/node/RequestToolScope.java#L85-L139
[window]: ../../../../spring-ai-alibaba/spring-ai-alibaba-agent-framework/src/main/java/com/alibaba/cloud/ai/graph/agent/node/ContextWindowAdvisor.java#L138-L192
[skills]: ../../../../spring-ai-alibaba/spring-ai-alibaba-agent-framework/src/main/java/com/alibaba/cloud/ai/graph/agent/interceptor/skills/SkillsInterceptor.java#L136-L176
[git-store]: ../../../backend/persistence/src/main/java/com/dataagent/persistence/service/PostgresGitChangeSetRepository.java#L50-L77
[old-batch]: ../../../backend/model/src/main/java/com/dataagent/model/chat/PendingToolBatch.java#L16-L40
[prop-test]: ../../../../spring-ai-alibaba/spring-ai-alibaba-agent-framework/src/test/java/com/alibaba/cloud/ai/graph/agent/AgentToolConfigPropagationTest.java#L60-L169
[rewrite]: ../../../../spring-ai-alibaba/spring-ai-alibaba-agent-framework/src/test/java/com/alibaba/cloud/ai/graph/agent/AgentToolCallingAdvisorBoundaryTest.java#L646-L681
[git-read]: ../../../backend/tool/src/main/java/com/dataagent/tool/git/GitRepository.java#L54-L67
[git-diff]: ../../../backend/tool/src/main/java/com/dataagent/tool/git/GitChangeSetService.java#L92-L104
[memory]: ../../../backend/runtime/src/test/java/com/dataagent/runtime/agent/MemoryBatchTest.java#L114-L125
[dbt]: ../../../backend/app/src/main/java/com/dataagent/app/workflow/DbtModelingWorkflow.java#L109-L174
