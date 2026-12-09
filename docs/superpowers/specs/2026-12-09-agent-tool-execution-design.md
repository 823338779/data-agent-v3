# Agent 工具声明与执行流程分离

日期：2026-12-09

状态：用户已于 2026-12-09 确认，进入实施

实施工程：`agent/`，独立 Git 仓库，当前分支 `runtime-impl`，设计基线 `77b52b0`

需求来源：[共享对话](https://chatgpt.com/s/cx_6b18d256186c8191a302051c4e8b897c)及本次需求澄清。

## 1. 意图与已确认要求

在当前工程的实际代码上重新完成职责拆分。共享对话中的“已经改好”不作为本工程已经实现的依据；当前代码仍由 `AgentToolCallingManager` 保存工具注册表、生命周期监听器和异常处理器。

用户已确认：

1. `ReactAgent` 持有工具集合和工具生命周期监听器。
2. 普通聊天和工作流节点统一通过 `ReactAgent.Builder` 声明工具，不再使用节点独有的 `nodeTools` 配置。
3. `AgentToolCallingManager` 只组织工具执行流程，执行需要的工具、监听器及其他生命周期依赖均由调用方当次传入。
4. **聊天和节点都只能使用 Builder 已声明的工具。** 这是用户在本次澄清中选择的统一规则。

本文将第 4 项具体化为：模型拦截器可以缩小本轮范围，不能扩大 Agent 的能力；同名回调也采用 Builder 中的原实现。这是设计者对声明边界的落实方案，随本文一起确认。

成功标准是：Agent 配置、单次请求、工具执行三者的边界清楚，多个 Agent 可以共用无状态 Manager，并保持各自工具、监听器和运行信息隔离。

## 2. 当前实现与必须修改的链路

| 位置 | 当前职责及问题 | 改造要求 |
| --- | --- | --- |
| `backend/runtime/.../agent/ReactAgent.java` | 持有 Manager；节点通过 `nodeTools` 声明工具名称 | 持有实际工具回调、监听器、异常处理策略；统一 Builder 配置 |
| `backend/runtime/.../agent/ReactLoop.java` | 向 Manager 获取模型选项；自动补充 `ask_user` 和 `startWorkFlow`；仅节点执行白名单过滤 | 自己组装请求，执行统一范围限制；内置工具也必须预先声明 |
| `backend/runtime/.../toolexecutor/AgentToolCallingManager.java` | 保存注册表和监听器；通过 `prepareToolExecution` 把事件与回执函数塞进 `ToolContext` | 无 Agent 级实例配置；显式接收当批执行依赖 |
| `backend/runtime/.../workflow/NodeContext.java` | `runReact`、`ReactRunner` 逐层传递工具名称集合 | 删除独立工具集合参数，使用目标 ReactAgent 的配置 |
| `backend/app/.../config/ChatConfiguration.java` | Spring 收集工具和监听器并装配 Manager | Spring 仍负责提供实例，工具和监听器改为装配到 Agent Builder |
| `backend/app/.../workflow/DbtModelingWorkflow.java` | 三个 Agent 共享工具注册表，依赖不同 `nodeTools` 限制 | 每个 Agent 直接声明自己需要的 ToolCallback |
| `backend/app/.../workflow/WorkflowChatRuntime.java` | 同一 Builder 供应器构造聊天 Agent 和工作流节点 | 明确聊天工具装配与节点工具装配，避免节点继承全部聊天工具 |
| `backend/app/.../api/ChatService.java` | 配置接口从 Manager 读取 `toolDefinitions()` | 从应用显式提供的工具清单生成描述，移除对 Manager 的目录依赖 |
| `backend/tool/.../workflow/StartWorkflowTool.java` | 创建时捕获当前运行的 handoff 回调 | 将固定声明与当次运行的 handoff 调度分开，允许构建 Agent 前显式声明 |

表内 `...` 是各模块的 Java 包前缀：`src/main/java/com/dataagent/runtime`、`src/main/java/com/dataagent/app` 或 `src/main/java/com/dataagent/tool`。

现有语义不能因为字段迁移而丢失：实际订阅的模型请求决定执行工具；工具拦截器允许改参数、短路和重试；回执按模型原始调用 ID/名称配对；`ask_user` 会暂停整批工具，回答后再执行剩余调用；工作流返工可重复访问同一节点。

## 3. 方案选择

围绕统一 Builder 后的工具范围，讨论了三种方案：

| 方案 | 收益 | 代价 | 结论 |
| --- | --- | --- | --- |
| 保留现有差异：聊天可动态替换，节点受限 | 现有普通聊天拦截器迁移成本低 | 聊天与节点仍有不同能力边界 | 未选择 |
| 聊天和节点统一受 Builder 声明限制 | 能力来源唯一，配置可直接审查 | 动态新增或同名替换工具的拦截器及测试需要迁移 | **用户选择** |
| 聊天和节点都允许动态替换 | 扩展最自由 | 节点的工具限制不再成立 | 未选择 |

以下为设计者提出的具体实现取舍，待随本文确认：直接迁移仓库内调用方，删除 Manager 配置 Builder 和旧 Spring `ToolCallingManager` 接口入口；使用一个简单的生命周期参数值对象，不新增工具注册中心、执行器接口体系或兼容适配层。

这是一次涉及运行时、应用装配与恢复链路的跨文件重构，需要完整设计和回归验证，但不更换 Agent 框架。

## 4. 目标职责与接口契约

### 4.1 ReactAgent：拥有配置

Builder 提供 `tools(...)`、`toolCallListeners(...)` 和 `toolExecutionExceptionProcessor(...)`。工具支持回调列表和可变参数，具体签名与现有 Builder 风格保持一致。

- `tools(...)` **替换完整清单**，不累加父 Builder 已有工具；空集合表示无工具。重复调用和列表/可变参数重载语义一致。
- `toolCallListeners(...)` 同样替换完整清单，保持声明顺序。
- 构建时复制列表，保证后续修改 Builder 或外部列表不影响已建 Agent；共享的 ToolCallback 和 Listener 实例仍由调用方确保可并发使用。
- 保留当前工具名称非空、重名拒绝和不支持 `returnDirect` 的约束，校验责任迁移至 Agent 构建边界。
- 默认异常处理器仍为 `DefaultToolExecutionExceptionProcessor(alwaysThrow=false)`，由 Agent 持有并在执行时传入。
- Manager 可作为无状态对象被多个 Agent 复用；不能通过设置 Manager 间接配置工具或监听器。
- `nodeTools` 字段和 Builder 方法删除；`admitted` 的业务语义不变。
- 用户后续确认：删除 `nodeInput`、`nodeOutput` 回调字段及 Builder 配置，节点输入输出使用工作流 state 的固定 `input` / `output` 字段（通过 `state.data()` 访问）。节点负责准备输入和保存 `spec`、`plan` 等业务结果；Agent 完成后写入 `output`。执行前清除上一节点的 `output`，暂停期间不生成本次输出，恢复仍沿用原模型批次。

不提供绕过 Builder 的全局工具解析器。已有注解工具确有调用方时，在装配边界使用现有 Spring `ToolCallbacks` 转换，不为此新建注册体系。

### 4.2 ReactLoop：形成实际模型请求和执行参数

ReactLoop 从 Agent 工具清单和模型默认选项组装本轮请求，保留模型参数、账号/会话上下文与既有 Hook/Interceptor 顺序。模型默认选项中的工具不能成为额外工具来源。

定义：

- `D`：Agent 构建时声明的工具名称及对应回调。
- `R`：本轮模型拦截器提出的工具名称列表。
- `E`：实际发给模型的有效工具，按 `R` 的顺序取 `D` 中的对应回调。

必须满足 `E ⊆ D`。拦截器提出的未声明名称被过滤；同名回调统一使用 `D` 中的原始回调及其定义，不能用同名新实例替换实现。无拦截器时 `E = D`，空请求工具列表保持为空。有效列表不允许重复名称；以首次出现顺序去重。

限制发生在模型拦截链通往实际模型调用的边界。`executedRequest` 仍在流实际订阅时记录，不能被仅构造但未订阅的备用请求覆盖。拦截器短路返回助手消息时，以进入拦截链的初始受限请求为执行依据；模型后的 Hook 若改写调用，也要接受相同校验。

在助手工具批次落库、触发生命周期或执行任何回调前，校验调用结构，并验证全部调用名称属于该次 `E`。模型伪造未提供工具时，拒绝整个批次，不先执行其中合法工具。普通聊天与节点一致。

删除以 `allowedTools == null` 隐式判定聊天/节点模式的做法。事件过滤、节点输出及 AgentHook 的现有差异在入口处显式表达，不能因删除工具白名单而改变。

### 4.3 Manager：执行调用方提供的批次

Manager 不保存工具注册表、监听器、异常处理器、事件订阅、回执写入函数或运行状态，不读取 Spring 容器，也不重新发现工具。

执行入口显式接收以下信息；参数组合和名称可由实施者结合现有类型确定：

| 信息 | 来源 |
| --- | --- |
| 原始模型调用批次及必要的消息历史 | ReactLoop |
| 本次 `E` 的实际 ToolCallback 列表 | ReactLoop 记录的有效请求 |
| 工具公开上下文，以及 sessionId/runId/轮次/助手消息序号 | 当前运行 |
| 工具拦截器、已有 `ToolCallExecutionContext` | Agent 配置与当前工作状态 |
| 生命周期参数：监听器列表、异常处理器、回执写入函数 | Agent 配置和 ReactLoop 当批组装 |

生命周期参数使用不可变值对象，例如 `ToolCallLifecycle`，只组合这些依赖。保留现有 `ToolCallExecutionContext` 给拦截器读取 config/state，避免改变其含义；生命周期依赖不挂到它的业务 state 中。

ReactLoop 将 Agent 配置的监听器与绑定当前事件输出的 `AgentRunHelper.sseToolListener(events)` 按既有顺序组成当批监听器列表。Manager 只调用传入的监听器，不自行创建 SSE 监听器。

删除 `prepareToolExecution` 及 `EVENT_SINK`、`RECEIPT_WRITER` 私有上下文键。模型选项、业务 ToolContext、拦截器 context 和 checkpoint 均不得承载监听器、事件函数、回执函数或其他运行闭包。

Manager 每批在局部建立名称到回调的索引。这是解析调用，不是持有注册表。工具拦截器改写目标名称时只能解析本次传入的工具，不得退回 Agent 全集或 Spring 全局集合。保留现有短路、重试与未知目标错误响应语义；ReactLoop 对模型原始批次的整批校验另行负责。改目标不赋予将普通调用升级为暂停或工作流切换的能力；控制类工具仍按第 5 节专用分支处理。

### 4.4 生命周期行为保持

每个普通工具调用按现有顺序进行：

1. 按注册顺序通知 `beforeToolCall`。
2. 执行工具拦截链与回调；显式重试位于链内。
3. 为模型原始调用生成一条最终回执并写入一次。
4. 写入成功后通知 `RECEIPT_COMMITTED`，SSE 才发布 `TOOL_COMPLETED`。
5. 写入失败时通知 `RECEIPT_WRITE_FAILED`，后续未开始的调用通知 `SKIPPED_BEFORE_EXECUTION` 并停止该批。

监听器自身异常继续记录日志，不中断执行；普通工具异常、`ToolExecutionException` 和回执写入异常仍按现有不同分支处理。异常处理器迁移所有权，不能顺带改变错误文本或 `isError` 约定。短路、重试后的回执仍与原调用 ID/名称配对。

## 5. 显式声明内置工具与应用装配

### 5.1 ask_user

删除 ReactLoop 自动补充 `AskUserTool` 的行为。应用聊天 Builder、spec-analyst 和 planner 显式声明该工具；developer 保持当前不具备提问工具的能力。通用空工具 Agent 不自动获得任何内置工具。

现有专用暂停分支保留：提问通过工具拦截器执行，实际提问只触发一次，校验提问信号来源与调用身份，不作为普通成功工具生成生命周期完成事件。包含提问的批次在回答前不执行其他工具。

### 5.2 startWorkFlow

工作流启动工具也必须在构建聊天 Agent 时显式加入 `tools(...)`，不能作为绕过 `D` 的运行时附加工具；节点不声明它。保留已有名称 `startWorkFlow`，不在此次重构中修改模型协议。

具体方案为：将 `StartWorkflowTool` 的工作流目录、schema 和参数解析，与当前 Run 的 handoff 回调解耦。它可由注册图的名称/描述构造；ReactLoop 在现有专用 handoff 分支取得经验证的 workflow/request，并调用该 Run 的 `RegisteredWorkflow.handoff`。当前捕获 `events`、序号、轮次和 checkpoint 的启动闭包由 ReactLoop 调度，不保存在共享 ToolCallback 中。

`StartWorkflowTool` 提供无副作用的参数解析方法，返回 workflow/request；ReactLoop 的独立启动分支调用该方法后调度 handoff。其 `ToolCallback.call(...)` 明确拒绝普通工具执行路径，抛出说明必须由运行时独立调度的异常。工具拦截器把普通调用重定向到 `startWorkFlow` 时，按现有普通工具异常规则产生错误结果，不启动工作流，也不能返回虚假的启动成功回执。Manager 无须新增工作流知识。普通调用被改为 `ask_user` 时，专用暂停流程不会被触发；其提问信号沿现有普通工具异常路径转为错误，不保存待答问题。上述控制调用边界是设计者的明确取舍，需要回归测试。

不新增通用控制信号框架。工作流启动仍要求单独一条调用；与其他工具混合时沿用当前整批不执行并要求模型重新选择的行为。有声明但没有对应注册工作流时不能启动；没有注册图时应用不声明此工具。

### 5.3 Spring 和 dbt 节点

Spring 继续提供工具和监听器实例，应用负责将清单传给 Builder。普通聊天工具仍来自当前应用业务工具集合，另外显式加入上述内置工具。

dbt 工作流通过构造注入实际需要的工具，在 `configure` 中直接调用各 Agent 的 `tools(...)`，不通过 Manager 或新增全局注册器按名称查找。

| Agent | 显式工具集合 |
| --- | --- |
| spec-analyst | `ask_user` |
| planner | `git_branches`、`git_list`、`git_search`、`git_read`、`git_diff`、`ask_user` |
| developer | `read_skill`、`git_list`、`git_search`、`git_read`、`git_begin_edit`、`git_edit`、`git_diff` |

review/commit 普通业务节点继续使用已有审阅及提交逻辑；不向上述模型 Agent 开放 `git_commit`。共用 Builder 供应器可继续传递 model、saver、hooks 和监听器，但各节点 `tools(...)` 必须替换清单，不能继承聊天的其他工具。

`ChatService.configuration()` 接收应用业务工具的只读清单，继续生成当前公开工具描述，保留现有排序和响应结构。配置接口不通过创建 Agent 触发模型配置校验，也不查询 Manager。运行专用的 `ask_user`/`startWorkFlow` 不借此次重构扩充配置接口原有展示范围。

## 6. 暂停与恢复的工具边界

恢复路径也必须显式传入工具和生命周期参数，不能遗留依赖 Manager 内部配置的第二套入口。新 Run 使用当前 Agent 配置、当前账号上下文、新的事件输出与回执写入函数，不复用旧 Run 闭包。

为了在跨 Run 后保留模型实际看到的范围，暂停时将 `E` 的名称列表写入待答原助手消息的框架元数据，例如 `runtime.allowedToolNames`。只保存字符串名称，不保存回调或上下文。当前 `CheckpointJson` 已读写消息 metadata，`ConversationTranscript.copyMessages` 也复制它；实现时需验证新字段在聊天和工作流快照中的往返，无须新增数据库列或修改前端 PendingQuestion 协议。元数据由运行时在模型后 Hook 执行完、保存待答消息前写入，不能信任模型或拦截器预填的同名字段。

恢复时：

1. 验证回答匹配当前待答问题，不重复执行 `ask_user`。
2. 从原批次元数据读取当时 `E`，与当前 Agent 声明 `D` 取交集，并用当前声明的原始回调解析。
3. 在任何剩余工具执行前验证整批剩余名称都在交集中；工具已撤下时整批停止，不静默扩大到当前 Agent 全集。
4. 沿用既有模型调用顺序执行剩余工具，将用户回答和剩余工具结果按原顺序组成响应，保持已有轮次预算和工作流节点输出时机。

设计者决定：历史待答快照若缺少有效范围元数据，明确拒绝执行剩余工具；不猜测原范围。仅有提问、没有剩余工具的旧批次可正常消费回答。历史完整消息、已完成会话及不涉及模型工具的 review/commit 等待不受影响。

缺少范围元数据或工具已撤下导致恢复失败时，当前 Run 按既有失败规则结束，保留原 checkpoint、工作流绑定、待答问题和草稿，不消费回答、不提交新成功快照。提示必须明确要求**新建会话重新发起需求**，不能误导用户在同一会话重复回答即可恢复。缺元数据的原批次不支持继续；仅因工具撤下而失败的批次，在恢复原工具声明后可再次回答。此次不增加“清除待答并从当前会话重启”接口或 UI。此项是已知的旧待答兼容边界，需实施说明和测试断言。

## 7. 范围、约束和迁移

本次包括运行时代码、应用装配、dbt 图配置、受影响测试与 `docs/agent-extensions.md` 的同步迁移。必须对当前代码重新实施，不能只新增平行版本而让旧调用链继续工作。

实施者需删除或替换全部仓库内旧调用点：Manager Builder、`modelOptions()`、`toolDefinitions()`、`prepareToolExecution()`、旧的 `executeToolCalls` 重载和 `nodeTools(...)`。保留使用中的 Spring AI 消息、选项、ToolCallback 等基础类型；移除不再适用的 `implements ToolCallingManager`，不新增模拟兼容入口。

不修改 ReactAgent 单次聊天受理约束、工作流返工路由、用户审阅/提交规则、业务工具本身、账户认证或模型协议；不引入新的框架、依赖、持久化服务或前端改版。除上述待答消息元数据外，不扩展 checkpoint 数据模型。

遵守 `agent/AGENTS.md`：Java 不使用 `var`，业务逻辑直白，不增加无依据的防御分支。工具声明、模型输入、恢复快照的一致性校验是本需求本身的一部分。

失败判据包括：Manager 换个字段名继续持有配置；聊天/节点仍有两套工具来源；模型可通过同名回调替换扩大能力；恢复时重新开放被过滤工具；SSE 或持久化函数泄露到工具上下文；仅修改生产代码而留下旧测试装配不能编译。

## 8. 验收与验证

### 8.1 必须覆盖的行为

| 场景 | 验收结果 |
| --- | --- |
| 两个 Agent 共用 Manager，工具/监听器/异常处理器不同 | 各自仅使用自己的配置；交错或并发执行没有串用 |
| Builder 多次设置 tools，或构建后修改原列表/Builder | 清单整体替换；已建 Agent 不受影响；空清单保持空 |
| 聊天和节点拦截器新增未声明工具 | 实际模型请求不包含该工具，实际回调不可执行 |
| 拦截器提供同名不同回调 | 使用 Builder 原回调和定义，替代回调不被调用 |
| 拦截器缩小范围，模型仍返回被排除工具 | 在任何批次副作用前失败 |
| 主/备用模型流预先构造，只订阅其中一个 | 执行实际订阅请求的工具子集和上下文 |
| Hook 或短路模型响应生成工具批次 | 同样验证有效工具范围 |
| 工具拦截器重试、短路、改参数或改目标 | 保持现有合法行为，不解析本批未提供的工具，最终只写一条回执 |
| 回执提交失败或监听器自身异常 | 保持既有通知顺序、跳过结果和停止规则 |
| 聊天/节点提问后恢复 | 不重复提问，剩余工具按顺序执行，当前运行依赖正确 |
| 暂停期间工具撤下、原请求子集缩小、旧快照缺元数据 | 不扩大能力、不执行部分批次；兼容结果符合第 6 节 |
| 空工具 Agent、未声明 ask_user/startWorkFlow | 不自动获得内置工具；伪造调用无法执行 |
| 普通工具拦截器把目标改成已声明的控制工具 | 不暂停、不切换工作流，返回错误结果；独立控制调用仍按专用分支执行 |
| dbt 三个 Agent 及 handoff | 工具集合符合第 5 节；review/commit/返工行为保持 |
| 配置接口 | 工具列表和排序保持，不依赖 Manager 注册表 |

### 8.2 复用现有验证位置

优先迁移并扩充 `AgentInterceptorParityTest`、`ToolInterceptorSemanticsTest`、`WorkflowReactResumeTest`、`DbtModelingWorkflowTest`、`AgentExtensionsTest`、`ChatSummarizationTest` 和 `AskUserBatchIT`。数据库消息元数据往返可在现有 checkpoint 序列化/持久化测试中验证。

当前 `AgentInterceptorParityTest` 的备用回调用同一个工具名替换实现，与已确认的新规则冲突：改为预声明不同名称的主/备用工具、用拦截器选择子集，同时另加同名替换不会生效的用例，不能仅删除原本实际订阅请求的验证目的。

实施完成后需运行相关模块编译、针对性单元测试，以及具备 PostgreSQL/Testcontainers 环境时的相关恢复集成测试。没有运行条件的检查必须明确列为未验证，不能以静态检查代替通过。本文写作阶段只验证文档和代码依据，不声称现有代码已完成改造或测试通过。

## 9. 留给实施者的选择

可自行决定生命周期值对象的最终命名、执行参数的合理组合、局部辅助方法、测试归属，以及保留无状态 Manager 注入还是由 Agent 使用默认实例。不得借此改变工具所有权、范围规则、生命周期时序和暂停恢复约束。

需在实施计划中明确具体文件、迁移顺序和验证命令。本文获确认后再进入实施计划和产品代码修改。
