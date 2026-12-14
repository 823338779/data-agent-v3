# 同批工具串行执行，工作流结束后由调用 Agent 续跑

> **2026-12-14 决策更新**　每个 Agent 内部按原顺序串行执行工具。仅显式 `ParallelAgent` 的不同分支可以并行，见[多 Agent 协作设计](2026-12-14-multi-agent-lifecycle-design.md)。该协作设计沿用的工作流接管和尾部跳过行为属于旧实现。本文单独规定工作流完成后由调用方继续执行的行为。并发草案可在提交 `476e1f7` 中查看。

## 先把工作流和后续工具分开

**外层负责整批工具。工作流只执行自己的节点、处理节点提问并交付结果。** 对于同一条助手消息里的 `[A, startWorkFlow, B, C]`，调用 Agent 保存原始批次。工作流只收到自己的任务输入，既拿不到 B、C 的调用列表，也没有继续执行它们的回调。

```text
外层 ToolBatchExecutor   执行 A → 遇到 startWorkFlow → 保存位置并返回
ChatRuntime              绑定实例，提交启动回执 → 调用 WorkflowRunner
WorkflowRunner           推进节点 → 如需答复，暂停并从原节点恢复 → 返回 END
ChatRuntime              提交实例结果 → 退出工作流 → 重新进入原 Agent
外层 ToolBatchExecutor   从 B 继续 → 执行 C → 配齐原批次回执
外层 ReactAgent          读取回执和工作流结果，继续推理
```

### 已确认的行为

- **同批严格串行。** 前一项完成后才处理下一项。工作流到达 END 并提交结果后，外层才可以执行后续工具。节点内的 Agent 也遵循串行规则。
- **遇到提问暂停整批。** `[ask_user, startWorkFlow]` 先等用户回答，再启动工作流。`[startWorkFlow, ask_user]` 先处理工作流内部的所有问题，结束后再执行外层提问。每次只有当前问题可以回答。
- **只拒绝冲突项。** `[startWorkFlow, git_commit, 查询]` 中，工作流先完成。轮到冲突的外层提交时记录「未执行」，再执行查询。用户选择保留草稿也不会取消后续查询。
- **选项 2，启动与交付分开。** 实例绑定事务提交后，`startWorkFlow` 只有一条「工作流已启动」回执。工作流结束时独立交付业务结果。即使没有后续工具，仍回到外层 ReAct。
- **范围 A，完整业务交付。** 外层汇报包括确认事项、实际变更、交付物、提交信息、验证和遗留事项。节点原文、内部提示词和日志留在工作流内。汇报 Skill 是外层能力，与批次续跑分开设计。

### 责任边界

| 组件 | 负责的事情 |
| --- | --- |
| `ToolBatchExecutor` | 持有原助手请求、已提交回执前缀、原工具范围和来源。到达 `startWorkFlow` 时立即交出启动请求，恢复时执行下一项。由它逐项决定执行或跳过后续外层调用 |
| `ReactAgent` | 进入时优先处理本 Agent 未完成的批次。整批回执配对后才继续调用模型 |
| `ChatRuntime` | 协调聊天与工作流。创建并绑定实例，交付启动回执，调用工作流。等待时提交断点，正常结束时将控制权交回原 Agent，运行失败时终止本轮 |
| `WorkflowRunner` | 按工作流名称、定义版本和实例快照推进节点。返回等待或结束快照，异常交由调度方处理。只执行节点定义的业务操作和节点 Agent 自己发起的工具调用 |
| `PostgresConversationStore` | 负责启动、推进、等待、完成和失败的短事务，校验账号、会话、执行权及实例版本 |

现有 [ToolBatchExecutor][batch] 会把从启动项到批次末尾的调用与预制跳过回执装入 `WorkflowHandoff`。[WorkflowRunner][runner] 会把这些回执写入历史并发布事件。当前后续工具没有真正执行。解耦需要移除这条传递路径。

- **进入工作流。** `WorkflowHandoff` 仅供调用 Agent 和 `ChatRuntime` 使用，包含启动请求、当前调用来源及恢复前缀所需的信息。`ChatRuntime` 按工作流名称、原始任务及该次 `request` 创建实例，启动事务只写当前启动回执。工作流侧不接收 `WorkflowHandoff`、外层批次、剩余调用、回执列表或恢复函数。
- **退出工作流。** `WorkflowRunner` 只返回当前实例的等待快照或结束快照与业务结果。它不修改 `chatState`，不决定外层下一项，不调用外层 `ReactAgent` 或 `ToolBatchExecutor`，不发送聊天终态。只有完成事务提交成功，`ChatRuntime` 才退出工作流作用域，交给调用 Agent 继续。
- **隔离节点。** 节点使用 `WorkflowSnapshot.nodeState` 及本次执行所需的账号、会话、工具上下文和事件能力。外层断点只在聊天侧。收窄当前 `WorkflowGraph.step` 和 `WorkflowNodeContext` 直接接收完整 `RunExecution` 的接口，节点运行视图不暴露 `chatState()` 或外层批次操作。将同一业务请求放在不同外层批次中，工作流接收的输入及结果格式保持一致。

## 方案比较（Approaches）

| 方案 | 效果与取舍 |
| --- | --- |
| **外层保存批次，工作流返回后由原 Agent 续跑（采用）** | 复用串行循环和已提交回执前缀。工作流只负责自身生命周期，需要区分工作流完成和聊天完成 |
| 工作流接收尾部调用或续跑回调 | 节点结束路径会承担外层权限、异常、回执与恢复职责，工作流必须了解调用者 |
| 启动工具返回后马上执行下一项 | 能保持调用发起顺序，但工作流等待审阅时查询已经执行，不符合本次要求 |

沿用 Spring AI、PostgreSQL 和 SSE，不引入工具线程池、批次并发开关、依赖推断或后台任务。多 Agent 协作方案单独描述委派能力，本文负责定义 `startWorkFlow` 的外层恢复行为。

## Spring AI Alibaba 源码调研

对照本地 `spring-ai-alibaba` 的 `5ee65c44a805bff78481d991370fa9ef764f43e8`（`2.1.0.2-SNAPSHOT`）。[框架 POM][saa-pom] 与 [本项目 POM](../../../pom.xml) 都使用 Spring AI `2.1.0`。下表记录源码与测试断言，链接指向与本仓库同级的检出目录。

| 实现依据 | 框架行为 | 本项目取舍 |
| --- | --- | --- |
| [默认设置][builder]、[串行循环][dispatch]、[批次收集][join] | 默认串行。子 Agent 返回暂停状态时，循环仍处理同批的其他调用 | 借鉴原序收集和避免重放。项目要求在第一次等待处立即退出循环，直到该调用可以继续 |
| [AgentToolCallingAdvisorBoundaryTest][siblings] | 串行和并行模式下，两个子 Agent 暂停时，中间工具均已执行一次。恢复后它没有重跑 | 本项目在第一个工作流等待时，中间工具的调用次数必须为 0，工作流结束后才变为 1 |
| [ToolCallResults][keys]、[AgentToolContinuations][resume] | 工具回执匹配原调用，人工答复按中断标识定位到具体的子执行 | 保持本项目同批 ID 唯一约束。跨批次用调用来源区分同名或同 ID 的工具，答复只认当前展示的问题 |
| [子图输入输出][subgraph]、[子图恢复测试][subtest]、[ChildCheckpoint][child] | 子图可声明输入和输出，恢复时选中原子图断点，测试断言父输入未被重复追加 | 聊天断点引用实例，节点状态只存在实例内。仅在 END 提取可交付字段 |
| [AgentTool 的执行与返回][agent-tool]、[AgentToolContext][context] | 子 Agent 完成后可把答案和选定输出合成一份工具结果 | 复用显式选择输出的思路，保留选项 2 的独立业务结果，启动回执不被覆盖 |
| [RequestToolScope][scope]、[ContextWindowAdvisor][window]、[SkillsInterceptor][skills] | 最终请求中的工具列表、上下文大小和技能加载都在模型调用边界处理 | 按实际出站工具范围执行。自动注入汇报 Skill，计入请求大小，保持工具授权不变 |

在该提交的临时副本运行了 17 个定向用例，全部通过。包括 [CompiledSubGraphTest][subtest] 5 例、[AgentToolConfigPropagationTest][prop-test] 3 例、[AgentToolCallingAdvisorBoundaryTest][siblings] 9 例，覆盖子图恢复、选定字段交付、同批暂停、过期答复和工具权限。该结果验证框架行为。本项目的严格串行与交付规则仍需按文末场景验收。

公开说明见 [Agent Tool](https://www.java2ai.com/en/docs/frameworks/agent-framework/advanced/agent-tool/) 和 [人工介入](https://www.java2ai.com/en/docs/frameworks/agent-framework/advanced/human-in-the-loop/)。本项目的单问题展示、草稿冲突规则与启动回执时机由业务约定决定。

## 调用方如何保存与恢复批次

一次 Run 对应一条已受理的用户请求，一个任务可以跨多个 Run。以 `[A, startWorkFlow(W), ask_user(Q), B]` 为例，A、B 是普通工具，W 有自己的审阅问题。

| 时机 | 外层已提交回执 | 当前等待 | 下一步由谁执行 |
| --- | --- | --- | --- |
| A 完成 | A | 无 | 外层调用启动工具 |
| W 启动事务提交 | A、已启动 | W | 工作流推进自己的节点。Q 和 B 尚未调用 |
| 节点等待审阅 | A、已启动 | W | 保存实例与外层断点，展示审阅问题，结束当前 Run |
| 用户答复，W 到达 END 并提交 | A、已启动 | 无 | `ChatRuntime` 接收 W 的独立结果，切回外层。外层执行 Q |
| Q 等待用户 | A、已启动 | Q | 只展示 Q，保存 W 的结果引用，结束当前 Run |
| 用户回答 Q | A、已启动、Q 的答复 | 无 | 外层执行 B |
| B 完成 | A、已启动、Q 的答复、B | 无 | 外层配好整批回执，带上 W 的业务结果调用模型 |

### 一个断点，两种等待原因

复用 [PendingToolBatch][old-batch]。原始工具及参数只存在外层助手消息里，`completedReceipts` 必须按 ID 和名称依次对应原批次的连续前缀。令 `k` 为前缀长度，按零起始下标恢复，无需另存游标。

| 断点 | 必须满足的条件 | 如何恢复 |
| --- | --- | --- |
| 等待用户 | `pendingQuestion` 有值，`calls[k]` 是对应的 `ask_user`。提问尚无回执 | 只消费本题答复，写入回执并保留 `receivedAt`，从 `k + 1` 继续 |
| 等待工作流 | `workflowInstanceId` 有值，`calls[k - 1]` 是对应的 `startWorkFlow`，其唯一启动回执已包含实例 ID | 收到同一实例已提交的结果后解除等待，直接从 `k` 继续。不能重调启动工具或再补一条回执 |

两种等待在同一 Agent 中互斥。工作流内部可有自己的节点问题，外层此时只等待实例。参考[框架的模型路由][edge]，外层重新调用模型必须同时满足两个条件，**当前没有等待项，并且 `k` 等于原调用数**。批次只有 `startWorkFlow` 时，启动回执已齐仍要等 END。整批结束时用 `AgentState.insertToolResponse` 在原请求后插入一条完整的 `ToolResponseMessage`。

### 首次启动和跨 Run 续答

1. `ToolBatchExecutor` 保留现有整批协议校验和原序循环。到达有效的启动调用时立即返回。外层暂存原 Run、助手消息序号、当前调用 ID、已提交前缀、答复时间和实际工具范围。未轮到的调用没有回执，也没有开始或跳过事件。
2. `ChatRuntime` 把本任务原始用户输入和启动参数中的 `request` 交给工作流构造初始快照。取得实例 ID 后，外层将唯一的启动回执与实例绑定一并提交，提交成功后将回执计入前缀、登记等待实例并发布启动完成事件。随后才运行第一个节点。
3. 节点直接 `askHuman` 或节点 Agent 调用 `ask_user` 时，问题、节点消息、访问 ID 和节点断点留在 `WorkflowSnapshot`。`PostgresConversationStore.begin` 优先领取与外层等待 ID 相符的实例，校验账号、会话、版本、问题和节点访问。用户答复只交给当前节点，节点再次提问时原外层前缀保持不变。
4. 实例完成事务成功后，`ChatRuntime` 收集交付并退出 `inWorkflow()`，重新进入原 Agent。`ReactAgent` 按等待原因区分工作流完成和本 Agent 的 `UserAnswer`。先恢复原批次，再推理。重入不重复追加用户输入，节点问答不能插进未配对的外层模型消息。
5. 续跑时重新解析外层工具，使用原批次的实际工具范围与当前权限的交集。已完成的回执不重放，剩余调用用原参数。再遇到提问或工作流时重复上述过程。工具请求需要新生成的 SHA 等返回值时，模型应在后续轮次构造参数。
6. 同一 Run 内保留外层 `agentIteration` 和全局消息序号。进入工作流不调用会清零的 `copyChatState`。新 Run 中聊天轮次重新计数，同一节点访问延续原计数。工具事件和回执始终关联原请求。

### 冲突只影响对应调用

外层按账号和会话判定草稿归属。[GitCommitTool][git-commit] 的业务参数只有提交说明，[修改集查询][change-set] 按账号和会话定位唯一的当前修改集。外层在校验原批次时识别 `startWorkFlow(workflow = "dbt-modeling")`。同批外层 `git_commit` 视为与该审阅冲突，即使当时还没有修改集 ID，也不提前运行工作流或猜测未来的目标分支。

- 对 `[git_commit, startWorkFlow, 查询]`，先给冲突提交写一条 `TOOL_SKIPPED` 回执，说明提交由工作流审阅决定，再启动工作流。只在当前项写入成功后发布跳过事件，不启动该工具。
- 对 `[startWorkFlow, git_commit, 查询]`，用户保留草稿时提交次数为零，确认提交时仅工作流提交节点执行一次。跳过回执到工作流结束并轮到外层提交时才写。两种情况下查询都在工作流结束后执行一次。技术失败终止本轮，未轮到的查询也不执行。
- 建议将同一草稿的外层 `git_discard` 纳入相同规则。保留草稿或提交被拒后，不能用原批次的提问答复授权重试。参考[拦截器改参测试][rewrite]，按实际调用目标落实权限与冲突检查。工作流只交付审阅结论，不接收外层调用来做判断。
- 普通 Git 编辑与读取按调用顺序看到前面已完成的变更，同一条记忆先改后删保留 [MemoryBatchTest][memory] 的顺序语义。取消因工具并发而引入的批次只读草稿副本和同资源写入一律拆批的要求。

### 事务与失败边界

| 时机 | 必须一起提交的内容 | 提交后 |
| --- | --- | --- |
| 启动 | 锁定活动 Run，创建并绑定实例，写唯一启动回执 | 发 `TOOL_COMPLETED`，开始第一个节点。回滚不启动节点 |
| 节点推进 | 按拥有者、状态和版本更新快照，必要时写直接提问的答复 | 使用新版本推进下一节点 |
| 工作流等待 | 实例置 `WAITING`，写外层断点、当前公开问题和本次 Run 终态 | 展示一个问题并关闭本次流。节点 Agent 已存的助手请求不重复写 |
| 领取答复 | 校验当前问题，创建新 Run，领取实例或消费外层问题，记录用户输入 | 只恢复当前问题。直接提问沿用序号 1 的答复回执，Agent 提问由工具批次补回执 |
| 工作流 END | 最后一次答复、最终快照与 `workflowResult` 一起提交，实例置 `COMPLETED` | 当前 Run 仍是 `RUNNING`。退出工作流后由外层恢复，工作流不生成聊天回复 |
| 外层提问或最终答复 | 可见消息、聊天快照和本次 Run 终态 | 提问时保留当前断点和已完成实例 ID，最终答复后结束本任务 |

[V22](../../../backend/persistence/src/main/resources/db/migration/V22__workflow_instance.sql) 对每会话一个活动工作流的限制保持不变。`ChatRunPersistenceService.bindWorkflowInstance` 目前只允许从空值绑定。建议允许在同一活动 Run 中，从本 Run 已完成的实例切换到新实例，支持同一批或后续轮次依次启动多次工作流。`chat_run.workflow_instance_id` 只表示最近绑定，不能用它枚举本任务的交付。

- **工具失败与运行失败分开。** 普通工具错误及无效启动参数按现有工具错误回执处理，随后继续下一项。工作流技术异常、超轮次或关键存储失败时终止当前 Run，后续工具不执行，保留已提交的回执与外部操作。没有证据的结果标为未确认，禁止自动重放。已完成实例不会因外层失败改写成失败。冷启动仍保留 `WAITING`，中断执行中的 Run 和实例。
- **领取后中断。** 外层答复沿用 `closeClaimedQuestion` 的备用快照逻辑。无活动 Run 和等待实例、最新聊天断点仍指向终态实例时，清理失效断点。两处都按调用 ID 保留已知回执，仅为模型协议缺失项补「执行结果未确认，不自动重试」，清除旧结果引用，不伪造公开回执。若节点答复在执行前因范围变化被拒绝，沿用 `rejectWorkflowResume` 退还原问题。
- **兼容。** `chat_checkpoint.pending_question` 继续存外层断点，在已有前缀和问题字段旁增加可选的 `workflowInstanceId`、`completedWorkflowIds` 与答复时间。只在 `workflow_instance.checkpoint` 中保存节点断点及最终结果。旧 `completedPrefix + question` 和更早的扁平问题按原序恢复，已执行项按 ID 复用。旧版尚未派发的尾部只在原答复被接受、原范围与当前权限交集校验通过后按新规则派发。旧工作流可能没有外层断点，继续原节点后仅交付可确认事实，已经记录跳过的工具永不重放。旧问题沿用原公开标识直至消费。

## 业务结果与汇报 Skill

### 每份结果由工作流定义明确组装

建议各工作流在 `WorkflowGraph` 上声明一个从结束快照提取结果的方法。只在 END 执行。`WorkflowRunner` 交回结果，`ChatRuntime` 调用存储层将其随最终快照提交。调用方不遍历节点。`backend/model` 的 `com.dataagent.model.workflow` 定义顶层 `WorkflowResult`。实例状态 `COMPLETED` 表示流程走完，实际交付以业务状态为准。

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
4. 现有 `ConversationSummarizerHook.beforeModel` 早于拦截器。建议按组装后的请求估算输入，计入技能、结果和最终工具描述。只压缩可以归档的旧历史，保留真实问题、当前完整工具批次及本任务全部结果。`max-tokens-before-summary` 是压缩触发值。实际输入仍超出模型容量时报告外层汇报失败，保留业务结果，不静默删掉部分实例。
5. 最终答复提交后不再自动注入此任务的结果和 Skill。以后若直接调用方是另一个 Agent，按同样规则向上一层交付。当前无需引入新的多层调度。

**Skill 应要求调用 Agent 逐一核对交付。** 对照用户目标合并所有实例的结果与其他工具回执，区分启动、业务完成和未确认状态。说明被拒绝的操作与原因。核对查询所用的环境和版本，避免把已发布口径的查询结果当成草稿验证。需要新结果才能完成的检查在后续轮次发起，权限和用户授权仍由运行时判断。向上层 Agent 保留可复用的业务事实和未决事项，向用户先说明结论，再给修改、证据及限制。

**示例答复（假设数据）**

> 昨天线上 GMV 是 128 万元。扣除退款的新口径已写入 `feature/gmv` 的 `models/orders.sql` 和 `models/metrics.yml`。按你的选择保留了草稿，未提交、未发布。已核对两处字段引用，尚未运行 `dbt build`。工作流结束后的线上查询使用已发布口径，不能验证草稿。

## 实时事件与历史

- 启动成功只发布一次完成事件。工作流等待期间，后续工具既不发开始或跳过事件，也不展示为结果未知。`ConversationViewMapper` 按原 Run、助手消息序号和已完成前缀识别尚未轮到的调用。当前题为 `ask_user` 时只显示这一项，后续项依然隐藏。只有真正发起过却缺少回执的调用显示「结果未确认」。
- 当前问题只来自活动节点或外层当前 `ask_user`。历史、SSE 和 `feedback.toolCallId` 对同一问题使用同一公开标识。建议按原 Run、原助手序号、原调用 ID 生成，直接提问沿用 UUID。服务端只接受当前题目允许的答复，再还原模型 ID。旧问题保留其原标识直至被消费。
- 跨 Run 回执写入本次 Run，关联原请求。前端续答后重读历史，按原调用定位卡片。避免因节点复用同一个工具 ID 覆盖外层进度。外层最终答复只发一次。

## 验收场景

用可控模型、工作流和工具替身记录调用、事务提交和 SSE 事件顺序。重点验证“谁执行了 B”和“B 在什么时候开始”。

| 场景 | 可观察结果 |
| --- | --- |
| 对比 `[W]` 与 `[W, B, C]` | 相同业务输入下，两次工作流收到的字段、节点路径和业务输出一致。工作流接口不含 B、C 或恢复函数。单独运行工作流不会执行 B、C 或生成其回执 |
| `[A, W, B, C]`，流程直接完成 | A → 启动提交 → W 运行 → END 提交 → 退出工作流 → 外层 B → 外层 C → 外层模型。B、C 使用外层工具范围，执行时 `inWorkflow()` 为假 |
| 流程多次等待，重建运行时后续答 | 每次等待期间 B、C 调用数为零，历史没有其跳过回执。最终恢复后 A、启动、B、C 各一次，节点不消费外层答复 |
| `[Q1, W, Q2, B]` | Q1 未答前 W 启动次数为零。W 的问题处理完后才出现 Q2，Q2 未答前 B 调用次数为零 |
| 仅有 `startWorkFlow` | 启动时回执已齐，外层模型仍不运行。END 提交后回到外层，取得独立结果与一条启动回执 |
| `[W, git_commit, 查询]` | 审阅期间没有预制的跳过回执。W 结束后仅跳过冲突提交，查询一次。保留草稿时提交次数为零，用户确认时仅工作流提交一次 |
| `[git_commit, W, 查询]`，W 为建模流程 | 外层按会话判定冲突。提交跳过回执先于 W 的启动回执，工作流内部没有收到提交指令。查询等到 W 完成 |
| `[W1, W2, B]`，同名流程 | W1 完成才启动 W2。W2 暂停后可按 ID 找回 W1，外层按序收集两份成果，B 只执行一次 |
| 普通工具报错、工作流失败、事务回滚、重启 | 普通错误按回执继续，技术中断停止批次。启动或 END 回滚不虚报成功，后续新任务不重放原批次 |
| 节点与外层复用调用 ID，旧断点，权限收窄 | 过期答复不消费新题，旧跳过项不重跑，越权工具不执行，跨 Run 卡片位置正确 |
| 长历史、复用草稿、提交待核实 | 完整结果与一次 Skill 正文只进调用方请求。区分本次增量和全量文件，待核实不重提、不汇报成功 |

覆盖 `ChatRuntimeTest`、`MemoryBatchTest`、`WorkflowNodeContextTest`、`PendingToolBatchCodecTest`、状态复制及摘要测试。用 `AgentPromptTest` 捕获实际模型输入。用独立 PostgreSQL 测试库执行 `PersistenceNamingIntegrationTest`，核验启动回执、等待断点、完成事务、实例版本及跨 Run 历史。前端测试核对实时与刷新展示。

## 实现边界

共享纯数据类型放在 `model` 对应使用域，数据库 Entity 留在 `persistence`。调度与批次执行在 `runtime`，业务策略与 dbt 工作流在 `app`，沿用现有存储层。遵守显式 Java 类型和独立顶层类型规则。接口命名、JSON 编解码辅助方法和测试夹具由实现者决定。

[saa-pom]: ../../../../spring-ai-alibaba/pom.xml#L89-L100
[builder]: ../../../../spring-ai-alibaba/spring-ai-alibaba-agent-framework/src/main/java/com/alibaba/cloud/ai/graph/agent/Builder.java#L156-L157
[edge]: ../../../../spring-ai-alibaba/spring-ai-alibaba-agent-framework/src/main/java/com/alibaba/cloud/ai/graph/agent/ReactAgent.java#L888-L926
[dispatch]: ../../../../spring-ai-alibaba/spring-ai-alibaba-agent-framework/src/main/java/com/alibaba/cloud/ai/graph/agent/node/AgentToolNode.java#L318-L335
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
[old-batch]: ../../../backend/model/src/main/java/com/dataagent/model/chat/PendingToolBatch.java#L16-L40
[prop-test]: ../../../../spring-ai-alibaba/spring-ai-alibaba-agent-framework/src/test/java/com/alibaba/cloud/ai/graph/agent/AgentToolConfigPropagationTest.java#L60-L169
[rewrite]: ../../../../spring-ai-alibaba/spring-ai-alibaba-agent-framework/src/test/java/com/alibaba/cloud/ai/graph/agent/AgentToolCallingAdvisorBoundaryTest.java#L646-L681
[memory]: ../../../backend/runtime/src/test/java/com/dataagent/runtime/agent/MemoryBatchTest.java#L114-L125
[dbt]: ../../../backend/app/src/main/java/com/dataagent/app/workflow/DbtModelingWorkflow.java#L109-L174
[git-commit]: ../../../backend/tool/src/main/java/com/dataagent/tool/git/GitCommitTool.java#L15-L37
[change-set]: ../../../backend/persistence/src/main/java/com/dataagent/persistence/service/GitChangeSetPersistenceService.java#L12-L19
[batch]: ../../../backend/runtime/src/main/java/com/dataagent/runtime/toolexecutor/ToolBatchExecutor.java#L94-L128
[runner]: ../../../backend/runtime/src/main/java/com/dataagent/runtime/workflow/WorkflowRunner.java#L27-L41
