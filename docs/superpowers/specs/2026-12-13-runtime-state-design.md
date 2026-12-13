# 简化聊天和工作流的运行状态

## 目标与取舍

方案 C 已选定，范围覆盖聊天、扩展和工作流。进一步精简后，建议只保留三个核心状态对象。普通聊天使用 `RunExecution` 和 `AgentState`，工作流另有一份 `WorkflowSnapshot`。聊天和节点各用独立的 `AgentState`。

| 方案 | 具体变化 | 取舍 |
| --- | --- | --- |
| A 局部打平 | 合并受理包装，快照直接持有消息和待答批次 | 影响面最小，仍需在聊天状态和快照之间来回转换 |
| B 统一聊天状态 | 聊天执行、保存和恢复都使用 `AgentState` | 消除聊天的双份字段定义，工作流仍有自己的模型消息和轮次转换 |
| C 一并梳理运行时（已选） | 在 B 的基础上让节点也使用 `AgentState`，明确 Run、扩展和工作流各自管理的数据 | 能同时简化两条恢复路径。代价是要明确可变对象的归属，并验证旧工作流断点 |

沿用现有数据库、JSON 键、历史接口、事件顺序、模型提示词和工具权限。保留每次写入的事务范围、工作流版本检查、失败处理和旧数据兼容。不改前端、工作流定义或记忆工具的行为。不引入通用状态容器、继承体系或新一套 DTO。

## AgentState 只保留四个字段

| 字段 | 为什么要保留 |
| --- | --- |
| `messages` | 模型要继续读取的消息，包括原工具请求和按顺序配对的回执 |
| `businessData` | 暂停后仍要恢复的业务数据。同一次节点访问内，节点代码与 Agent 共享这一份数据 |
| `pendingToolBatch` | 暂停位置、已完成回执及原工具范围。待答问题从批次读取，无需另存 |
| `agentIteration` | 当前 Agent 已调用模型的次数。节点暂停后仍须累计，不能借续答重置上限 |

本表的 `agentIteration` 对应现有 `AgentState.modelIteration`。保留工具键 `modelIteration` 和工作流 JSON 键 `iterations`。

从上一版提案中去掉以下六项。当前 Java 实现中，前五项由 `AgentRunContext` 提供，只有 `workflowHandoff` 已经是 `AgentState` 的字段。

| 移出项 | 使用方式 |
| --- | --- |
| `tools` | `ReactAgent.run` 的局部变量。一次调用解析一次，恢复时按当前权限重新解析 |
| `agentName` | 直接使用 `ReactAgent` 上的名称，节点暂停时由工作流记录待恢复的 Agent |
| `agentInput` | 调用参数。普通聊天取用户原文，节点首次执行取现有模板输入，节点恢复时为空 |
| `answer` | 普通聊天将本次答复传给批次恢复逻辑。工作流由实例保存已领取的答复，节点消费一次 |
| `attributes` | 每次进入 `ReactAgent.run` 创建局部 Map，供本次 Hook 和拦截器共享。恢复时重建 |
| `workflowHandoff` | 工具批次返回已有的 `WorkflowHandoff`，由 `ReactAgent.run` 返回给 `ChatRuntime` |

## 主流程与类型去留

| 操作 | 当前写法 | 目标写法 |
| --- | --- | --- |
| 取已恢复的聊天消息 | `admitted.runStartContext().getCheckpointState().executionState().messages()` | `run.chatState().messages()` |
| 取解码后的聊天待答问题 | `saved.state().executionState().pendingQuestion()` | `state.pendingQuestion()` |
| 在工作流领取时校正原工具批次 | 重新构造 `WorkflowReactState`、`WorkflowSnapshot` 和 `WorkflowBinding` | 只替换本次读取的 `nodeState` 中的待答批次 |
| 在模型和工具扩展里读消息 | `context.state().messages()` | `state.messages()` |

建议删除以下九个类型，不新增状态类。

| 删除 | 现有职责由谁承担 |
| --- | --- |
| `AdmittedRun`、`RunStartContext` | `ChatService` 在受理事务内直接初始化 `RunExecution` |
| `AgentRunContext` | 执行时按需传入状态和本次调用的局部变量 |
| `Checkpoint` | 在存储代码中使用现有 `ChatCheckpointEntity` 获取原 Run ID，按需解码为 `AgentState` |
| `CheckpointState`、`AgentExecutionState` | `AgentState` 表达工作数据，聊天存储显式读写三个字段 |
| `RestoredToolBatch` | `CheckpointJsonCodec` 在刚解码的 `AgentState` 上还原原始调用和待答批次 |
| `WorkflowBinding` | 实例 ID 和乐观锁版本直接由 `WorkflowSnapshot` 持有 |
| `WorkflowReactState` | `WorkflowSnapshot` 记录节点位置和暂停的 Agent 名称，`AgentState` 保存节点数据、消息、轮次和待答批次 |

## 聊天受理与执行

1. `ChatService.stream` 建立事件流。在原受理事务内锁定账号、取得工具凭据、生成新 Run ID 并构造 `RunExecution`。使用 Spring 注入的存储实例。`PostgresConversationStore.begin` 用这个 ID 登记运行，向本次 Run 交付聊天状态和可选工作流快照。事务直接返回该 Run，提交成功后才调度，回滚不发送事件。任务退出时仍关闭事件流。
2. `ChatRuntime` 接收 Run、用户原文和回复标识。若有工作流，直接恢复该实例，在聊天消息中追加用户答复。普通聊天通过 `chatState` 是否为空判断是否需要初始化系统指令，删除 `checkpointRestored`。未找到已完成快照时才为空，已有快照即使消息列表为空也算恢复。普通提问追加用户消息，待答恢复则把答复交给原批次，不重复追加用户消息。
3. 普通聊天完成时，`RunExecution` 使用自身的账号、Run ID、序号和轮次提交最终消息及状态，提交成功后再发送完成事件。流式中断只保留已展示的正文和失败终态。工作流接管后由 `WorkflowRunner` 负责终态，聊天不会再提交一次。

### 聊天读写与副本

`ChatCheckpointPersistenceService` 继续只查询已完成运行的最新一条快照。写领取后的备用快照、关联工作流提问时，从这条记录取原 Run ID。数据库 Entity 限于存储代码。`ConversationStore.finishCompleted`、`finishWorkflow` 和 `ChatCheckpointPersistenceService.put` 直接接收聊天的 `AgentState`。保持现有逐列编码，禁止序列化整个运行对象。

| 数据 | 聊天检查点 | 工作流节点 |
| --- | --- | --- |
| 工作消息 | `model_messages` | 仅暂停的 Agent 写入 `activeReact.messages` |
| 待答工具批次 | `pending_question`，工作流接管后聊天侧为空 | `activeReact.pendingBatch` |
| 业务数据 | `business_data` | `data`，和聊天使用不同的 Map |
| Agent 模型轮次 | 新 Run 从 0 开始 | 同一次节点访问恢复 `activeReact.iterations`，新访问归零 |
| 工作流交接指令、工具实例、凭据、扩展属性、事件与流式缓冲 | 不保存 | 不保存 |

数据库读取每次解码出独立对象，交给本次执行。写入时同步编码，存储实现不得保留调用方的可变引用。内存测试存储也要在存取时隔离副本。取消 `ConversationTranscript.checkpoint` 和 `restoreState` 之间的类型转换，复用现有消息、媒体字节、元数据和嵌套业务数据的复制逻辑，只在两份数据需要独立存活时复制。复制待答批次时也要隔离已完成回执里的可变媒体。无需在每次调用模型或工具前复制状态。

普通聊天领取答复时有两份状态必须同时存在。执行线程需要原批次及已完成回执，数据库要立即保存已经消费问题的备用状态。只在独立副本上插入收尾回执并清空待答，沿用原 Run ID 写入。回执紧跟原助手请求，保留 Hook 后加的消息、已完成前缀及错误标志。未确认的操作仍标为结果未知。后续失败不能让同一答复再次生效。

## Run、扩展与工作流交接

`RunExecution` 管理一次请求的账号、会话、Run ID、工具上下文、事件、公开消息序号、Run 轮次、流式正文和写入。它持有聊天状态与可选的当前工作流快照。是否已进入工作流从快照是否存在判断。工作流接管后同一 Run 继续共享 Git 工具上下文。

`ReactAgent.run(run, state, agentInput, answer)` 保留现有入参。Hook 和拦截器的内部 Java 签名随之调整，只传各阶段使用的数据。工具实现、账号凭据和临时属性都不写入 `businessData`。

- `beforeAgent` 为本次解析出的工具绑定账号并更新知识库目录。首次检索结果只放在本次调用的局部 `attributes` 中，供后续模型拦截器使用。续答仍跳过首次检索。
- 模型和工具执行器共享这批工具实例。保留工具参数定义的动态刷新、拦截器缩小工具范围、执行时的权限检查以及 Hook 顺序。原 `AgentRunContext` 的工具上下文键迁到已有的 `AgentTool`，键值不变。
- 普通执行和从待答恢复都可能触发工作流交接。`ToolBatchExecutor` 补齐当前批次回执后返回 `WorkflowHandoff`，ReAct 循环立即结束。`afterAgent` 可通过返回的交接信息和状态中的待答批次区分三种结果。正常完成和待答均无交接返回值。`ChatRuntime` 把交接信息直接传给 `WorkflowRunner.start`，工作流与启动回执仍在同一事务中提交。

两个轮次各自推进。`RunExecution.modelIteration` 标记事件和持久化消息，`AgentState.agentIteration` 限制单个 Agent 最多调用模型 100 次，也用于工具上下文。普通聊天续答在首次模型调用前写入的回执仍是第 0 轮。工作流续答沿用现有第 1 轮起点，代码直接提问的回执占用序号 1，工具提问由批次从序号 1 开始提交。

## 工作流节点

启动工作流时分配实例 ID，初始版本为 0。领取或推进时保留上一次提交的快照和准备写入的下一份快照。按原条件校验账号、会话或拥有者、实例、状态和版本。只有提交成功后才用新版本的快照替换 Run 中的旧快照。工作流定义版本和实例版本分别校验。

建议的 `WorkflowSnapshot` 字段如下。

```text
instanceId, instanceVersion
workflowName, definitionVersion, nodeId, nodeVisitId
nodeState          一份 AgentState，独占节点的业务数据
activeAgentName    只有暂停的 Agent 才有值
activeVisitId      原工具批次所属的节点访问，恢复时与 nodeVisitId 核对
directQuestion     只有代码直接提问时才有值
answer             本次领取的答复
```

- 节点进入时，`WorkflowNodeContext` 操作当前快照的独立工作副本，不再把业务数据、待答和答复拆成另一组字段。节点代码、Agent 和 Hook 访问同一份业务数据，保留 `businessData()`、`toolContext()`、`askHuman()` 和 `runAgent()` 用法。纯代码节点只使用业务数据，消息为空，无需创建模型请求。
- 新节点访问只继承业务数据，重新生成 `nodeVisitId`，清空消息、批次、轮次、暂停标识和答复。即使返工回到同名节点，也按新访问处理。Agent 正常完成后将结果写到指定业务键，后续独立调用从自己的系统指令和输入开始。
- 恢复仍由 `WorkflowGraph.step` 从头执行当前节点。节点代码负责根据已保存的业务数据跳过已完成的步骤。现有 dbt 工作流的每个节点至多调用一次 Agent。若同一节点先调用 A 再调用 B，B 暂停后仍由节点代码决定如何直接回到 B。运行时只恢复当前暂停的工具批次，不记录节点内每次方法调用的位置。
- 节点直接提问时保存 `directQuestion`。Agent 暂停时保留当前消息、轮次和批次，记下 Agent 名称。统一由 `pendingQuestion()` 返回直接问题或当前批次的问题，内存里每个问题只有一个来源。恢复时消费原问题一次，继续原访问，不重取已展示的审阅内容，不重跑已完成的工具。
- 领取旧批次时，先核对原助手调用，再用公开历史中的序号修正本次从库中读出的批次。完成领取后，执行只修改工作副本。工具范围变化时从上一次提交的快照清掉本次答复并归还待答。其他失败按原规则保存已消费的答复和未完成终态。
- 聊天与节点使用不同的 `AgentState` 实例。工作流接管时，为聊天保留一份只含交接后消息与聊天业务数据的副本，后续只追加用户答复、公开问题或结果。节点内部提示词、模型正文和业务数据不能进入聊天检查点。原有工具调用、回执与进度仍按历史和事件规则展示。

### 兼容已有数据

`WorkflowInstanceStore` 保持 `node/visitId/data/activeReact/pending/answer` 及内部键。Agent 暂停时从同一问题生成顶层 `pending` 和批次内的问题，历史查询仍可只读顶层。旧数据没有 `pendingBatch` 时从顶层问题和助手 metadata 还原。解码时分别读取顶层 `visitId` 和 `activeReact.visitId`。保留两个值是为了让 `WorkflowNodeContext.runAgent` 仍在原来的执行阶段核对访问 ID 和 Agent 名称，发现不匹配时走原有失败流程。

聊天和工作流共用原有断点解码规则。保留旧版工具名转换、回执前缀、允许的工具范围、原 Run 和消息序号、旧记忆确认及后续跳过标记。新记忆工具继续直接执行，工作流仍只读。保留 `PendingQuestion` 和 `PendingToolBatch` 的区别，前者可展示给用户，后者还包含服务端恢复信息。

## 实施边界与验收

沿用 `model` 中的共享类型、`runtime` 中的执行和副本处理、`persistence` 中的编解码与 Entity、`app` 中的受理事务和调度。遵守仓库的 Java 类型与包规则。具体私有方法、构造器写法和测试夹具由实现者决定。无需引入依赖、数据库迁移或兼容旧内部 Java 构造器的包装类。

| 验收场景 | 应看到的结果 | 主要测试 |
| --- | --- | --- |
| 受理提交、回滚、新聊天、恢复已有空快照 | 提交后才运行，回滚不发送事件，只有新聊天补系统指令 | 受理测试、`ChatRuntimeTest` |
| 状态复制、摘要和工作流接管 | 修改消息元数据、媒体或嵌套业务数据不会改变已保存状态。首次执行和续答交接均只启动一次工作流，不再调用聊天模型 | `ConversationTranscriptStateTest`、`ConversationSummarizerTest`、`ChatRuntimeTest` |
| 同批多次提问、旧记忆答复、领取后失败 | 回执按原顺序关联，只消费一次，已执行工具不重放 | `MemoryBatchTest`、`PersistenceNamingIntegrationTest` |
| 两种工作流提问、返工、工具范围变化、超轮次 | 续答继续原访问，返工重新计数，第 100 轮暂停后恢复不能再调用模型，拒绝恢复可归还原问题 | `WorkflowNodeContextTest`、`ChatRuntimeTest` |
| 新旧快照往返和错误访问 ID | JSON 键与旧数据兼容，错误访问无法驱动节点，公开问题与断点一致 | `PendingToolBatchCodecTest`、`PersistenceNamingIntegrationTest` |
| 扩展隔离、工具权限、流式失败 | Hook 顺序、工具范围、事件序号、失败正文和历史可见性不变 | `AgentExtensionsTest`、`KnowledgeToolScopeTest`、`MemoryToolScopeTest`、`ChatRuntimeTest` |

完成实现后核对 `AgentState` 只有上述四个实例字段，生产代码和测试都不再引用已删除的九个类型。执行后端 Maven 测试。另用专用 PostgreSQL 测试库开启 `naming.db.tests=true` 运行集成测试，核实确有用例执行。默认跳过不能证明持久化兼容。
