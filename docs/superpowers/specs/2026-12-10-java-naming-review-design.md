# Java 全项目命名审查与统一调整建议

- 日期：2026-12-10
- 状态：审查建议，待用户审阅；不代表已批准执行重命名。
- 审查基线：当前工作区，HEAD 为 b2de241。扫描范围见附录。
- 用户选择：全面统一风格，覆盖 class、record、变量；同时检查关联接口、枚举、常量和测试辅助类型。
- 本次交付：仅文档。未修改 Java、前端、数据库或工具协议，未运行构建和测试。

## 1. 结论与边界

最值得优先处理的是：持久化接口 Saver 范围不明、业务层与持久层的 GitChangeSetService 同名、快照里的 pendingQuestion 已经保存整个工具批次、消息序号与工作流版本命名混杂，以及异常类型缺少 Exception 后缀。其次统一依赖对象、工具入参 record、集合索引、JSON 字符串与解析对象的命名。

全面统一不意味着给每个名字加长前缀。清晰的领域词、短作用域内的通用算法变量、框架约定名可以保留；统一的是“同一含义用同一词，不同含义能区分”。

审查覆盖五个模块的全部 150 个 Java 源文件（147 个生产文件、3 个测试文件），共 9,620 行；包含 118 个 class、58 个 record、27 个 interface、7 个 enum 声明。计数包括嵌套和方法内命名类型，不包括匿名类、第三方类型和生成代码。逐文件检查类型、record 组件、字段、常量、参数、局部变量及 lambda 参数，对重点建议追踪生产调用和序列化边界。这是静态人工命名审查，不是编译器证明，也不把所有未列出的名字宣称为绝对无歧义。

本次不拆类、不合并接口、不引入 DTO/VO 层，不改异常处理、事务、业务算法。方法名仅列出与属性改名直接关联的访问器，以及少量明显沿用错误业务术语的联动项。

## 2. 方案选择（Approaches）

| 方案 | 内容 | 取舍 | 结论 |
|---|---|---|---|
| 业务含义优先 | 全量检查，只调整明显歧义 | 修改少，但后缀、依赖命名等风格仍不统一 | 未选 |
| 全面统一风格 | 统一领域词、类型角色、后缀、变量和单位，并标记兼容边界 | 涉及文件较多，需分批做符号重命名和契约验证 | 用户已选 |

下面的具体目标名称、枚举风格和兼容处理方式是本次审查提出的建议，尚未经用户逐项确认。它们可供后续实施计划使用，本次不进入代码实施。

已有的 [运行时简化设计](2026-12-10-agent-runtime-simplification-design.md) 和 [实施计划](../plans/2026-12-10-agent-runtime-simplification.md) 涉及 ReactLoop、PostgresSaver、ToolBatchProgress 等类型。本文以当前实际源码为依据，不把旧文档中已经不存在的类型列为当前待改项；若简化工作先落地，应把建议应用到最终保留的职责上，不为即将删除的类单独安排改名。

## 3. 统一规则与领域词

### 3.1 类型与角色

| 场景 | 建议统一规则 |
|---|---|
| 普通类、record、接口 | UpperCamelCase，名称表达领域对象或职责 |
| 数据库行 | 保留现有 Entity 后缀，不改为 DO |
| MyBatis 映射 | 保留 Mapper；仅当对应实体改名时联动 |
| 表级持久化服务 | 使用 XxxPersistenceService，区别于应用业务 XxxService；不为遵守后缀而新增接口 |
| 跨表/领域存储边界 | 保留现有 Store/Repository 角色；实现名称加具体职责或技术前缀，见 T01—T05 |
| Web 入参与出参 | XxxRequest / XxxResponse；已有领域对象不因被返回就全部改成 Response |
| 工具 JSON 入参 record | XxxArguments；与 HTTP Request 区分，不再混用 Input、Query、Calculation |
| 控制流返回类型 | Outcome 表示控制结果，Receipt 表示工具回执；两者不互换 |
| 异常 | XxxException，包括嵌套异常 |
| 抽象父类 | AbstractXxx；不为改名改变继承结构 |
| 枚举 | 建议统一不加 Enum，沿用当前多数类型如 AgentTerminalStatus、ConversationRunStatus；只改 AgentEventTypeEnum |
| 嵌套通用模式 | Builder、受限上下文内的 Status 可以保留；跨文件独立导入后难理解的 Answer、Entry 等补领域词 |

阿里巴巴命名摘要中的异常后缀、布尔字段、抽象类规则纳入参考。其 Enum 后缀及 Service 接口/Impl 建议不机械套用：本项目多数枚举不带 Enum，服务多为具体实现，本轮优先统一现有架构，不制造接口层。

### 3.2 变量词汇表

| 含义 | 统一词 |
|---|---|
| 聊天会话标识 | sessionId；Conversation 保留给会话视图/历史领域类型，ChatSession 保留给现有表实体族，不全局替换成 conversationId |
| 一次受理运行 | runId；不要把 run 与 modelIteration 或 nodeVisitId 合并 |
| 一次模型调用轮次 | modelIteration；数量/上限用 modelIterationCount / maxModelIterations |
| 工作流 Run 对外累计轮次 | runModelIteration；与节点内 modelIteration 区分 |
| 运行内消息序号 | messageSequence；下一待分配序号 nextMessageSequence |
| 工具发起消息序号 | assistantMessageSequence；来源运行中的序号 originAssistantMessageSequence |
| 工作流定义版本 / 实例乐观锁版本 | definitionVersion / instanceVersion；账号配置版本 configVersion |
| 节点标识 / 同一节点的一次访问 | nodeId / nodeVisitId |
| 待答问题 / 暂停工具批次 | pendingQuestion / pendingToolBatch |
| 已提交的连续前序回执 | completedReceipts；保留“按调用顺序连续前缀、含错误回执”的不变量，不解释为只含成功结果 |
| 未提交的回执 | uncommittedReceipts；它们不一定代表工具已经执行 |
| 模型名称 / 模型客户端 | modelName / chatModel；摘要客户端 summaryModel |
| Gitea 仓库规范名 | repositoryName，值为 owner/repo；允许 URL 的原始输入用 repositoryInput |
| Git 分支 / 提交哈希 / 树或 blob 对象哈希 | branchName / commitSha / objectSha |
| JSON 原文 / 已解析参数 | argumentsJson / arguments；存储字段用 XxxJson |
| 普通业务状态 / 恢复状态 | agentState / checkpointState；特定工作流数据用 workflowData |
| 工具上下文 Map / Spring ToolContext / GitToolContext | toolContextValues / toolContext / gitToolContext |
| 回调 / 工厂 | eventConsumer、receiptWriter、agentBuilderFactory、reactRunnerFactory |
| 集合 / 索引 | 复数名；Map 用 XxxByYyy 指明键的含义 |
| 单位 | Millis 或项目已有 Ms 表示毫秒（本项目统一保留 durationMs）；Nanos 表示 nanoTime 单位；Bytes、Chars 分开 |

保持 Git、Gitea、Json、Sql、Dbt、Uuid 的现有 Java 单词大小写风格；ReAct 在说明中按算法名书写，Java 类型继续用 React，不引入 ReActAgent 一套拼写。日志字段 log、main 的 args、泛型 T、简单循环 i、通用复制器 key/value、比较器 left/right 保留。

### 3.3 清单标签

- **优先**：名称与实际内容不符，或容易混淆业务角色，建议先调整。
- **统一**：主要是全项目风格一致性，和对应模块改名一起做。
- **依赖**：受已有运行时简化方案影响，先确定最终保留类型。
- **J**：Java 符号、构造器、访问器、引用同步改。
- **W**：公开 HTTP/SSE、工具 JSON/schema 或外部协议；本轮建议保留现有线上的字段和值。
- **D**：数据库列、SQL 占位符或已持久化 JSON；保留现有格式，调整 Java 映射。
- **B**：Spring Bean 名、按名注入、启动类及配置绑定。
- **L**：局部变量，可用 IDE 符号重命名。
- 表中“统一”不是功能缺陷；“依赖”不是授权删除或重构。

## 4. class、接口、record 名称调整清单

| 编号 / 建议级别 | 位置 | 当前名称 → 建议名称 | 依据与影响 |
|---|---|---|---|
| T01 优先 | [persistence/Saver.java:21](../../../backend/runtime/src/main/java/com/dataagent/runtime/persistence/Saver.java#L21)；[PostgresSaver.java:54](../../../backend/app/src/main/java/com/dataagent/app/PostgresSaver.java#L54) | Saver → ConversationStore；PostgresSaver → PostgresConversationStore | 保存会话、Run 与工作流推进，补足领域范围；不命名为只存历史的 MessageStore。J/B；若跨表职责在简化中改变，按最终职责复核 |
| T02 统一 | [persistence/CheckpointSaver.java:10](../../../backend/runtime/src/main/java/com/dataagent/runtime/persistence/CheckpointSaver.java#L10)；[service/ChatCheckpointService.java:24](../../../backend/persistence/src/main/java/com/dataagent/persistence/service/ChatCheckpointService.java#L24) | CheckpointSaver → CheckpointStore；ChatCheckpointService → ChatCheckpointPersistenceService | 统一读写存储边界与表级服务角色。J/B |
| T03 优先 | [service/GitChangeSetService.java:13](../../../backend/persistence/src/main/java/com/dataagent/persistence/service/GitChangeSetService.java#L13) | persistence.GitChangeSetService → GitChangeSetPersistenceService | 与 tool.GitChangeSetService 区分；业务服务保留原名。已有显式 Bean 名 gitChangeSetPersistenceService 可保持。J/B |
| T04 统一 | [service/ChatRunService.java:14](../../../backend/persistence/src/main/java/com/dataagent/persistence/service/ChatRunService.java#L14)；[service/ChatSessionService.java:16](../../../backend/persistence/src/main/java/com/dataagent/persistence/service/ChatSessionService.java#L16)；[service/GitFileChangeService.java:17](../../../backend/persistence/src/main/java/com/dataagent/persistence/service/GitFileChangeService.java#L17)；[service/HistoryMessageService.java:26](../../../backend/persistence/src/main/java/com/dataagent/persistence/service/HistoryMessageService.java#L26)；[service/UserAccountService.java:13](../../../backend/persistence/src/main/java/com/dataagent/persistence/service/UserAccountService.java#L13)；[service/UserRepositoryConfigService.java:12](../../../backend/persistence/src/main/java/com/dataagent/persistence/service/UserRepositoryConfigService.java#L12) | 分别 → ChatRunPersistenceService、ChatSessionPersistenceService、GitFileChangePersistenceService、HistoryMessagePersistenceService、UserAccountPersistenceService、UserRepositoryConfigPersistenceService | 都直接围绕实体和 MyBatis 读写；与 app.AccountService、ChatService 业务层区分。J/B，全部构造注入与 Bean 定义联动 |
| T05 统一 | [service/GitChangeSetStore.java:22](../../../backend/persistence/src/main/java/com/dataagent/persistence/service/GitChangeSetStore.java#L22)；[service/MemoryStoreService.java:25](../../../backend/persistence/src/main/java/com/dataagent/persistence/service/MemoryStoreService.java#L25)；[service/WorkflowStore.java:27](../../../backend/persistence/src/main/java/com/dataagent/persistence/service/WorkflowStore.java#L27) | → PostgresGitChangeSetRepository、PostgresMemoryStore、WorkflowInstanceStore | 前两者实现领域 Repository/Store；后者实际保存 workflow_instance。仅改类名，不改接口位置或拆服务。J/B |
| T06 优先 | [account/AccountFailure.java:4](../../../backend/model/src/main/java/com/dataagent/model/account/AccountFailure.java#L4)；[account/AccountService.java:207](../../../backend/app/src/main/java/com/dataagent/app/account/AccountService.java#L207)；[git/GitRepository.java:79](../../../backend/tool/src/main/java/com/dataagent/tool/git/GitRepository.java#L79) | → AccountException、RepositoryConfigurationBlockedException、GitRepositoryException | 三者均为异常；嵌套位置保持，GitRepository.GitRepositoryException 的导入联动。J |
| T07 优先 / 依赖 | [workflow/NodeContext.java:93](../../../backend/runtime/src/main/java/com/dataagent/runtime/workflow/NodeContext.java#L93) | Paused → WorkflowPausedException | 当前是暂停控制异常；若简化方案改为显式节点结果并删除它，则无需实施此改名。J |
| T08 统一 | [RuntimeImplApplication.java:11](../../../backend/app/src/main/java/com/dataagent/app/RuntimeImplApplication.java#L11) | RuntimeImplApplication → AgentApplication | 应用入口包含 HTTP、账号、持久层装配，RuntimeImpl 是历史模块描述。文件、main 引用及启动配置联动。J/B |
| T09 统一 | [git/GiteaTool.java:19](../../../backend/tool/src/main/java/com/dataagent/tool/git/GiteaTool.java#L19)；[metric/DeployedQueryTool.java:31](../../../backend/tool/src/main/java/com/dataagent/tool/metric/DeployedQueryTool.java#L31)；[memory/MemoryTools.java:16](../../../backend/tool/src/main/java/com/dataagent/tool/memory/MemoryTools.java#L16) | → AbstractGiteaTool、AbstractDeployedQueryTool、MemoryToolConfiguration | 前两者是抽象工具父类；后者是定义两个工具 Bean 的配置类。J/B |
| T10 优先 | [service/CheckpointJson.java:37](../../../backend/persistence/src/main/java/com/dataagent/persistence/service/CheckpointJson.java#L37)；同文件 :47 | CheckpointJson → CheckpointJsonCodec；RestoredPending → RestoredToolBatch | 表达双向编解码及恢复对象；RestoredToolBatch 同时携带清理后的消息和批次，保留这层含义说明。J |
| T11 优先 | [account/AccountService.java:39](../../../backend/app/src/main/java/com/dataagent/app/account/AccountService.java#L39)；同文件 :40、:42 | Identity → AccountProfileResponse；RepositoryConfiguration → RepositoryConfigurationResponse；Blocker → RepositoryConfigurationBlocker | 分别是公开身份摘要、仓库配置视图及阻塞配置修改的会话信息；AccountIdentity 仍保留为内部账号标识。J/W，字段按 V 表处理 |
| T12 统一 | [account/AccountController.java:21](../../../backend/app/src/main/java/com/dataagent/app/account/AccountController.java#L21)；同文件 :29；[account/AuthenticationController.java:19](../../../backend/app/src/main/java/com/dataagent/app/account/AuthenticationController.java#L19) | ConfigurationRequest → RepositoryConfigurationRequest；PlatformTokenRequest → PlatformTokenUpdateRequest；Registration → RegistrationRequest | 统一 HTTP 请求角色，CsrfResponse 保留。J/W |
| T13 优先 | [workflow/WorkflowSnapshot.java:31](../../../backend/model/src/main/java/com/dataagent/model/workflow/WorkflowSnapshot.java#L31)；同文件 :37 | ReactFrame → WorkflowReactState；Answer → WorkflowUserAnswer | 前者保存节点 ReAct 消息、轮次、断点；后者是已接收用户答复，不是模型回答。J/D |
| T14 优先 | [agent/ReactLoop.java:240](../../../backend/runtime/src/main/java/com/dataagent/runtime/agent/ReactLoop.java#L240)；同文件 :242 | BatchLocation → ToolBatchOrigin；Outcome → ReactLoopOutcome | 前者是原工具批次的运行和助手消息位置；后者为循环结果。J；后者若被简化方案替换，不另行保留旧包装 |
| T15 统一 | [toolexecutor/ToolBatchOutcome.java:20](../../../backend/runtime/src/main/java/com/dataagent/runtime/toolexecutor/ToolBatchOutcome.java#L20)；同文件 :30 | NeedUserInput → AwaitingUserInput；StartWorkflow → WorkflowHandoff | 统一结果类型为状态/名词，避免与执行动作或 StartWorkflowTool 混读；Completed 保留。J |
| T16 优先 | [workflow/AbstractWorkflowGraph.java:8](../../../backend/runtime/src/main/java/com/dataagent/runtime/workflow/AbstractWorkflowGraph.java#L8)；[workflow/NodeContext.java:16](../../../backend/runtime/src/main/java/com/dataagent/runtime/workflow/NodeContext.java#L16) | AbstractWorkflowGraph → AbstractWorkflowDefinition；NodeContext → WorkflowNodeContext | 前者实际是构建 WorkflowGraph 的定义模板，后者明确工作流节点上下文；WorkflowGraph 和 WorkflowDriver 保留。J/B |
| T17 统一 | [workflow/NodeContext.java:97](../../../backend/runtime/src/main/java/com/dataagent/runtime/workflow/NodeContext.java#L97)；同文件 :101 | ReactRunner → ReactNodeRunner；ReactResult → ReactNodeOutcome | 与聊天 ReAct 执行区分，结果可完成或等待。J |
| T18 统一 / 依赖 | [helper/AgentRunHelper.java:20](../../../backend/runtime/src/main/java/com/dataagent/runtime/helper/AgentRunHelper.java#L20)；[helper/SummarizationHelper.java:23](../../../backend/runtime/src/main/java/com/dataagent/runtime/helper/SummarizationHelper.java#L23)；[interceptor/SkillsInterceptor.java:18](../../../backend/runtime/src/main/java/com/dataagent/runtime/interceptor/SkillsInterceptor.java#L18) | → AgentRunSupport、ConversationSummarySupport、SkillCatalogInterceptor | 前两者不只做单一发布/摘要生成，Support 比错误命名为 Publisher/Generator 更准确；后者实际注入技能目录。J/B；前两项收益较小，可随相关模块统一 |
| T19 依赖 | [helper/ToolBatchProgress.java:13](../../../backend/runtime/src/main/java/com/dataagent/runtime/helper/ToolBatchProgress.java#L13) | 若仍需保留 → LegacyToolBatchMetadata | 当前读写 metadata 旧断点格式，已有显式 PendingToolBatch；先完成简化方案对旧结构的去留，不能误删兼容读取。J/D |
| T20 统一 | [agent/AgentEventTypeEnum.java:6](../../../backend/model/src/main/java/com/dataagent/model/agent/AgentEventTypeEnum.java#L6) | AgentEventTypeEnum → AgentEventType | 统一当前多数枚举无 Enum 后缀的风格；枚举成员名称及 SSE event 字符串保持。J/W |
| T21 优先 | [git/GiteaClient.java:39](../../../backend/tool/src/main/java/com/dataagent/tool/git/GiteaClient.java#L39)；同文件 :146、:369 | Entry → GitTreeEntry；Commit → GitCommitResult；BoundedBody → SizeLimitedBodySubscriber | 树项的 sha 可能是 tree/blob；提交返回只包含 SHA/URL；最后一个是限制响应体大小的订阅器。J |
| T22 优先 | [git/GitRepository.java:53](../../../backend/tool/src/main/java/com/dataagent/tool/git/GitRepository.java#L53)；同文件 :95、:327 | Target → RepositoryBranch；Snapshot → RepositorySnapshot；Page → ResultPageAccumulator | 分别表示仓库分支、固定提交叠加草稿视图、受大小限制的分页累积器；不是数据库 Repository 接口。J |
| T23 统一 | [git/GitRepository.java:249](../../../backend/tool/src/main/java/com/dataagent/tool/git/GitRepository.java#L249)；同文件 :284；[git/GitText.java:13](../../../backend/tool/src/main/java/com/dataagent/tool/git/GitText.java#L13) | 方法内 Context → SearchMatchCollector；Range → ReadLinesCollector；Line → ScannedLine | 说明搜索相邻行收集、读取行收集和扫描行结果；GitText 与 LineBuffer 名称保留。J/L |
| T24 统一 | [CalculateTool.java:24](../../../backend/tool/src/main/java/com/dataagent/tool/CalculateTool.java#L24)；[CurrentTimeTool.java:26](../../../backend/tool/src/main/java/com/dataagent/tool/CurrentTimeTool.java#L26)；[ConvertTimeZoneTool.java:29](../../../backend/tool/src/main/java/com/dataagent/tool/ConvertTimeZoneTool.java#L29)；[DaysBetweenTool.java:28](../../../backend/tool/src/main/java/com/dataagent/tool/DaysBetweenTool.java#L28) | Calculation → CalculateArguments；TimeQuery → CurrentTimeArguments；TimeZoneQuery → ConvertTimeZoneArguments；DateRange → DaysBetweenArguments | 这些 record 是特定工具输入，并非通用计算或日期范围模型。J/W，schema 属性保持 |
| T25 统一 | [git/GitBeginEditTool.java:11](../../../backend/tool/src/main/java/com/dataagent/tool/git/GitBeginEditTool.java#L11)；[git/GitBranchesTool.java:14](../../../backend/tool/src/main/java/com/dataagent/tool/git/GitBranchesTool.java#L14)；[git/GitCommitTool.java:11](../../../backend/tool/src/main/java/com/dataagent/tool/git/GitCommitTool.java#L11)；[git/GitDiffTool.java:12](../../../backend/tool/src/main/java/com/dataagent/tool/git/GitDiffTool.java#L12)；[git/GitDiscardTool.java:12](../../../backend/tool/src/main/java/com/dataagent/tool/git/GitDiscardTool.java#L12)；[git/GitEditTool.java:12](../../../backend/tool/src/main/java/com/dataagent/tool/git/GitEditTool.java#L12)；[git/GitListTool.java:14](../../../backend/tool/src/main/java/com/dataagent/tool/git/GitListTool.java#L14)；[git/GitReadTool.java:14](../../../backend/tool/src/main/java/com/dataagent/tool/git/GitReadTool.java#L14)；[git/GitSearchTool.java:14](../../../backend/tool/src/main/java/com/dataagent/tool/git/GitSearchTool.java#L14)；[skills/ReadSkillTool.java:27](../../../backend/tool/src/main/java/com/dataagent/tool/skills/ReadSkillTool.java#L27) | 各自 Input → GitBeginEditArguments、GitBranchesArguments、GitCommitArguments、GitDiffArguments、GitDiscardArguments、GitEditArguments、GitListArguments、GitReadArguments、GitSearchArguments、ReadSkillArguments | 消除十个同名输入类型，统一工具入参后缀。J/W |
| T26 统一 | [memory/MemoryTools.java:17](../../../backend/tool/src/main/java/com/dataagent/tool/memory/MemoryTools.java#L17)；同文件 :18；[workflow/StartWorkflowTool.java:65](../../../backend/tool/src/main/java/com/dataagent/tool/workflow/StartWorkflowTool.java#L65) | GetMemoryRequest → GetMemoryArguments；SaveMemoryRequest → SaveMemoryArguments；WorkflowSelection → StartWorkflowArguments | 与其他工具一致；MemoryResponse 保留。最后一个是校验后的启动参数，并不执行工作流。J/W |

## 5. 字段、record 组件和跨方法参数

### 5.1 模型、快照和运行控制

| 编号 / 级别 | 位置 | 当前名称 → 建议名称 | 业务依据 / 联动 |
|---|---|---|---|
| V01 优先 | [chat/PendingToolBatch.java:17](../../../backend/model/src/main/java/com/dataagent/model/chat/PendingToolBatch.java#L17)；[toolexecutor/ToolBatchOutcome.java:23](../../../backend/runtime/src/main/java/com/dataagent/runtime/toolexecutor/ToolBatchOutcome.java#L23)、:34 | completedPrefix → completedReceipts；question → pendingQuestion；originAssistantSequence → originAssistantMessageSequence | 明确回执内容、待答问题和来源助手消息序号；Completed.receipts 也统一 completedReceipts。J/D；对应编解码键保持 |
| V02 优先 | [persistence/CheckpointState.java:13](../../../backend/model/src/main/java/com/dataagent/model/persistence/CheckpointState.java#L13)；:23；[agent/AgentState.java:18](../../../backend/runtime/src/main/java/com/dataagent/runtime/agent/AgentState.java#L18)；[workflow/WorkflowSnapshot.java:32](../../../backend/model/src/main/java/com/dataagent/model/workflow/WorkflowSnapshot.java#L32) | SystemState → AgentExecutionState；system → executionState；pendingBatch → pendingToolBatch | 明确是 Agent 执行状态，不是系统配置或任意批次；messages 在该状态上下文可保留。J/D |
| V03 优先 | [workflow/WorkflowSnapshot.java:14](../../../backend/model/src/main/java/com/dataagent/model/workflow/WorkflowSnapshot.java#L14) | node → nodeId；visitId → nodeVisitId；data → businessData；activeReact → activeReactState；pending → pendingQuestion | 与 CheckpointState 业务数据和待答词汇统一；ReactFrame.visitId 同改 nodeVisitId。J/D |
| V04 优先 | [workflow/WorkflowSnapshot.java:31](../../../backend/model/src/main/java/com/dataagent/model/workflow/WorkflowSnapshot.java#L31)、:37 | iterations → modelIterationCount；Answer.feedback → questionReply；Answer.text → answerText | 数量与单轮序号区分；QuestionReply 不包含回答正文。receivedAt 保留，仍是现有时间字符串，不改类型。J/D |
| V05 优先 | [workflow/WorkflowBinding.java:4](../../../backend/model/src/main/java/com/dataagent/model/workflow/WorkflowBinding.java#L4)；[workflow/WorkflowGraph.java:15](../../../backend/runtime/src/main/java/com/dataagent/runtime/workflow/WorkflowGraph.java#L15)；[workflow/AbstractWorkflowGraph.java:9](../../../backend/runtime/src/main/java/com/dataagent/runtime/workflow/AbstractWorkflowGraph.java#L9) | WorkflowBinding.instanceId/version → workflowInstanceId/instanceVersion；两个图定义中的 name/version → workflowName/definitionVersion | 避免实例锁版本与定义版本混淆；WorkflowSnapshot.start(version, firstNode) → (definitionVersion, firstNodeId)。J/D |
| V06 优先 | [api/ChatRequest.java:28](../../../backend/model/src/main/java/com/dataagent/model/api/ChatRequest.java#L28)；[persistence/Saver.java:24](../../../backend/runtime/src/main/java/com/dataagent/runtime/persistence/Saver.java#L24)；[PostgresSaver.java:69](../../../backend/app/src/main/java/com/dataagent/app/PostgresSaver.java#L69)；[agent/ReactAgent.java:132](../../../backend/runtime/src/main/java/com/dataagent/runtime/agent/ReactAgent.java#L132)；[workflow/WorkflowChatRuntime.java:75](../../../backend/app/src/main/java/com/dataagent/app/workflow/WorkflowChatRuntime.java#L75) | QuestionReply feedback → questionReply | 表示待答关联标识及动作，不是泛化反馈。JSON feedback 保持；DbtModelingWorkflow 的业务数据键 feedback 是返工意见，含义不同，不做全局替换。J/W/D |
| V07 优先 | [persistence/RunStartContext.java:16](../../../backend/model/src/main/java/com/dataagent/model/persistence/RunStartContext.java#L16)、:19 | state → checkpointState；workflow → workflowBinding | 可恢复状态与运行中的 AgentState 区分，工作流对象实际含实例版本。J |
| V08 优先 | [agent/ModelRequest.java:19](../../../backend/runtime/src/main/java/com/dataagent/runtime/agent/ModelRequest.java#L19)；[toolexecutor/ToolInvocation.java:9](../../../backend/runtime/src/main/java/com/dataagent/runtime/toolexecutor/ToolInvocation.java#L9) | ModelRequest.context → runContext；ToolInvocation.call/context/state → toolCall/runContext/agentState；withArguments 的 arguments → argumentsJson | 多种上下文同时出现时必须区别。Builder、Hook、Interceptor 同类参数联动。J |
| V09 优先 | [agent/ReactLoop.java:240](../../../backend/runtime/src/main/java/com/dataagent/runtime/agent/ReactLoop.java#L240)、:242 | BatchLocation.runId/sequence → originRunId/originAssistantMessageSequence；Outcome.reply/workflow/assistantSequence/unwritten → assistantMessage/workflowHandoff/assistantMessageSequence/uncommittedReceipts | reply 也可能是含工具调用的消息；unwritten 是启动和跳过回执，不能称 executedResults。J |
| V10 优先 | [toolexecutor/ToolCallLifecycle.java:10](../../../backend/runtime/src/main/java/com/dataagent/runtime/toolexecutor/ToolCallLifecycle.java#L10)；[toolexecutor/ToolCallOutcome.java:8](../../../backend/runtime/src/main/java/com/dataagent/runtime/toolexecutor/ToolCallOutcome.java#L8) | saveReceipt → receiptWriter；ToolCallOutcome.Status/status → CompletionStatus/completionStatus | 前者是回调值；后者反映回执提交/跳过状态，不等于工具成功与失败；receipt、failure、durationMs 保留。J |
| V11 统一 | [persistence/Saver.java:29](../../../backend/runtime/src/main/java/com/dataagent/runtime/persistence/Saver.java#L29)；[helper/ConversationTranscript.java:52](../../../backend/runtime/src/main/java/com/dataagent/runtime/helper/ConversationTranscript.java#L52)；[PostgresSaver.java:157](../../../backend/app/src/main/java/com/dataagent/app/PostgresSaver.java#L157) | sequence → messageSequence；assistantSequence → assistantMessageSequence；iteration → modelIteration | 仅适用于消息落库和恢复参数；runSequence、fileSequence 保留自身领域。ASSISTANT_SEQUENCE → ASSISTANT_MESSAGE_SEQUENCE，常量值保持。J/D |
| V12 优先 | [agent/ReactLoop.java:74](../../../backend/runtime/src/main/java/com/dataagent/runtime/agent/ReactLoop.java#L74)；[workflow/WorkflowChatRuntime.java:132](../../../backend/app/src/main/java/com/dataagent/app/workflow/WorkflowChatRuntime.java#L132)；[agent/ReactAgent.java:180](../../../backend/runtime/src/main/java/com/dataagent/runtime/agent/ReactAgent.java#L180) | publicIteration → runModelIteration；nodeRunner(sequence, iteration) → (nextMessageSequence, runModelIteration) | 工作流多个节点共用的对外轮次计数，不是 Java 可见性。AtomicInteger 保持原类型。J |
| V13 统一 | [agent/ReactAgent.java:54](../../../backend/runtime/src/main/java/com/dataagent/runtime/agent/ReactAgent.java#L54)、:57、:70、:71、:81、:87 | name → agentName；model → chatModel；instruction → nodeInstructionTemplate；outputKey → outputDataKey；maxIterations → maxModelIterations；admitted → chatRequestAdmitted | 区分系统提示词、节点模板、输出业务键和一次聊天入场标记。Builder 和 DEFAULT_NAME/DEFAULT_MAX_ITERATIONS 同步。J |
| V14 统一 | [agent/ReactIterationLimitException.java:6](../../../backend/runtime/src/main/java/com/dataagent/runtime/agent/ReactIterationLimitException.java#L6)；[agent/ReactLoop.java:69](../../../backend/runtime/src/main/java/com/dataagent/runtime/agent/ReactLoop.java#L69) | iterations → modelIterationCount；NOTE → ITERATION_LIMIT_MESSAGE；nodeExecution → workflowNodeExecution | 明确计数、消息与节点执行模式。J |
| V15 统一 | [workflow/NodeContext.java:19](../../../backend/runtime/src/main/java/com/dataagent/runtime/workflow/NodeContext.java#L19)；[workflow/WorkflowGraph.java:18](../../../backend/runtime/src/main/java/com/dataagent/runtime/workflow/WorkflowGraph.java#L18) | data/frame/pending/runners → businessData/activeReactState/pendingQuestion/reactRunnerFactory；nodes/edges → nodeActionsById/nextNodeResolversById | 数据角色和 Map 的键/值用途更明确；ReactResult.text/frame/question → answerText/activeReactState/pendingQuestion。J |
| V16 统一 | [agent/AgentRunContext.java:16](../../../backend/model/src/main/java/com/dataagent/model/agent/AgentRunContext.java#L16)、:28、:32 | toolContext → toolContextValues；withIteration(iteration) → withModelIteration(modelIteration)；withAssistantSequence(sequence) → withAssistantMessageSequence(assistantMessageSequence) | Map 与 Spring ToolContext 区分；常量字面量不变。J |
| V17 统一 | [agent/AgentEvent.java:16](../../../backend/model/src/main/java/com/dataagent/model/agent/AgentEvent.java#L16)；[agent/AgentToolCall.java:23](../../../backend/model/src/main/java/com/dataagent/model/agent/AgentToolCall.java#L23)；[persistence/ConversationSnapshot.java:16](../../../backend/model/src/main/java/com/dataagent/model/persistence/ConversationSnapshot.java#L16) | type → eventType；result → resultText；error → toolExecutionFailed；sessionSummary → conversationSummary | 保留 JSON type/result/error/sessionSummary 等原有字段，AgentEvent 已有映射的 iteration/tool/status 同样保持。J/W |

### 5.2 配置、账号与持久层

| 编号 / 级别 | 位置 | 当前名称 → 建议名称 | 业务依据 / 联动 |
|---|---|---|---|
| V18 优先 | [config/ChatProperties.java:19](../../../backend/model/src/main/java/com/dataagent/model/config/ChatProperties.java#L19)、:25、:27、:30、:41、:43 | provider → providerName；model → modelName；maxIterations → maxModelIterations；providers → providerEndpointsByName；Protocol → ModelApiProtocol | ModelEndpoint.model 与 SummaryModelProperties.provider/model 同步；这组涉及配置绑定，先保留旧 JavaBean 绑定属性，内部用词先统一，不能只 Rename Field。J/B/W |
| V19 统一 | [config/SummaryModelProperties.java:16](../../../backend/model/src/main/java/com/dataagent/model/config/SummaryModelProperties.java#L16)；[api/ChatConfigResponse.java:16](../../../backend/model/src/main/java/com/dataagent/model/api/ChatConfigResponse.java#L16) | maxTokens → maxOutputTokens；ChatConfigResponse.configured/model/baseUrl/maxIterations/tools → modelConfigured/modelName/modelBaseUrl/maxModelIterations/availableTools | maxTokens 实际传入模型输出限制；外部配置键和 JSON 名保持。J/B/W |
| V20 优先 | [account/AccountToolContext.java:6](../../../backend/model/src/main/java/com/dataagent/model/account/AccountToolContext.java#L6)；[account/AccountController.java:21](../../../backend/app/src/main/java/com/dataagent/app/account/AccountController.java#L21)、:29；[account/AccountService.java:40](../../../backend/app/src/main/java/com/dataagent/app/account/AccountService.java#L40) | repository → repositoryName（规范化后）；token → giteaToken 或 platformToken；tokenConfigured → giteaTokenConfigured；expectedVersion → expectedConfigVersion；credentialError → credentialErrorMessage | 区分两套凭据。HTTP repository 可接受 URL，因此请求组件建议 repositoryInput，而输出/上下文为 repositoryName。KEY → TOOL_CONTEXT_KEY，值 account 保持。J/W |
| V21 优先 | [account/AccountFailure.java:5](../../../backend/model/src/main/java/com/dataagent/model/account/AccountFailure.java#L5)；[account/TokenCipher.java:22](../../../backend/app/src/main/java/com/dataagent/app/account/TokenCipher.java#L22) | status → httpStatus；configuredKey → encryptionKeyBase64 | HTTP 状态不同于业务状态；部署密钥是 Base64 文本。TokenCipher 的通用 token、ciphertext 可保留。J |
| V22 优先 | [entity/BaseEntity.java:24](../../../backend/persistence/src/main/java/com/dataagent/persistence/entity/BaseEntity.java#L24)；[entity/UserAccountEntity.java:32](../../../backend/persistence/src/main/java/com/dataagent/persistence/entity/UserAccountEntity.java#L32)；[entity/UserRepositoryConfigEntity.java:33](../../../backend/persistence/src/main/java/com/dataagent/persistence/entity/UserRepositoryConfigEntity.java#L33) | isDeleted → deleted | 避免 Boolean 属性访问器歧义；显式映射 is_deleted 并保留 TableLogic。生成 getter/setter 引用同步。J/D |
| V23 优先 | [entity/ChatCheckpointEntity.java:22](../../../backend/persistence/src/main/java/com/dataagent/persistence/entity/ChatCheckpointEntity.java#L22)、:24、:26 | modelMessages → modelMessagesJson；pendingQuestion → pendingToolBatchJson；businessData → businessDataJson | 三者均是 JSON 字符串，第二项保存完整批次断点；列名 model_messages/pending_question/business_data 保持。J/D |
| V24 优先 | [entity/WorkflowInstanceEntity.java:19](../../../backend/persistence/src/main/java/com/dataagent/persistence/entity/WorkflowInstanceEntity.java#L19)、:21、:25、:26、:28 | instanceId → workflowInstanceId；definition → workflowName；version → instanceVersion；status → workflowStatus；checkpoint → workflowSnapshotJson | 明确标识、定义名、锁版本与 JSON；原列名和数据库状态值保持。J/D |
| V25 优先 | [entity/HistoryMessageEntity.java:19](../../../backend/persistence/src/main/java/com/dataagent/persistence/entity/HistoryMessageEntity.java#L19)、:22、:24、:27、:28 | id → messageId；seq → historySequence；timestamp → occurredAt；payload → messagePayloadJson；metadata → eventMetadataJson | seq 是数据库历史排序序号，不能改成运行内 messageSequence；metadata 保存 runId 等事件元数据。原列名及带引号 timestamp 映射保持。J/D |
| V26 优先 | [entity/MemoryItemEntity.java:20](../../../backend/persistence/src/main/java/com/dataagent/persistence/entity/MemoryItemEntity.java#L20)、:21、:22、:25 | pkId → memoryItemId；id → encodedMemoryKey；idHash → memoryKeyHash；keyName → memoryKey | 区分行主键、namespace/key 编码与哈希。MemoryKey record 的 namespace/key 序列化顺序和名称保持，避免改变已有哈希。J/D |
| V27 统一 | [git/GitChangeSet.java:12](../../../backend/model/src/main/java/com/dataagent/model/git/GitChangeSet.java#L12)、:14、:15、:18、:20；[entity/GitChangeSetEntity.java:18](../../../backend/persistence/src/main/java/com/dataagent/persistence/entity/GitChangeSetEntity.java#L18)；[entity/GitFileChangeEntity.java:18](../../../backend/persistence/src/main/java/com/dataagent/persistence/entity/GitFileChangeEntity.java#L18)、:22 | id → changeSetId；repository → repositoryName；branch → branchName；files → fileChangesByPath；committedSha → committedCommitSha；GitFileChangeEntity.fileId/path → fileChangeId/filePath | 领域模型与存储行、文件路径索引统一；Status 嵌套枚举保留。列与工具输出键保持。J/D/W |
| V28 统一 | [chat/PendingQuestion.java:7](../../../backend/model/src/main/java/com/dataagent/model/chat/PendingQuestion.java#L7)；[chat/QuestionReply.java:6](../../../backend/model/src/main/java/com/dataagent/model/chat/QuestionReply.java#L6) | question → questionText；options → answerOptions；kind → questionKind；actions → allowedActions；QuestionReply.action → selectedAction | 区分问题正文、可选动作与选中动作。工具解析、HTTP、SSE、Fastjson 存储均受影响，字段名仍使用旧协议。J/W/D |

### 5.3 全项目重复出现的依赖与基础变量

下面是按静态类型和业务角色应用的规则，不允许无条件搜索替换同名文本；附录所有文件都属于扫描范围。

| 编号 / 级别 | 已核对位置 | 当前名称 → 建议名称 | 依据 / 联动 |
|---|---|---|---|
| V29 统一 | [account/AccountService.java:44](../../../backend/app/src/main/java/com/dataagent/app/account/AccountService.java#L44)；[PostgresSaver.java:57](../../../backend/app/src/main/java/com/dataagent/app/PostgresSaver.java#L57)；[service/GitChangeSetStore.java:23](../../../backend/persistence/src/main/java/com/dataagent/persistence/service/GitChangeSetStore.java#L23)；[service/ChatCheckpointService.java:25](../../../backend/persistence/src/main/java/com/dataagent/persistence/service/ChatCheckpointService.java#L25) | 表级服务 accounts/configurations/sessions/runs/changeSets/files/historyMessages → userAccountPersistenceService/repositoryConfigPersistenceService/chatSessionPersistenceService/chatRunPersistenceService/gitChangeSetPersistenceService/gitFileChangePersistenceService/historyMessagePersistenceService | 服务不是数据集合；所有注入字段及构造参数同步。J/B |
| V30 统一 | [account/AccountController.java:27](../../../backend/app/src/main/java/com/dataagent/app/account/AccountController.java#L27)；[api/ChatController.java:43](../../../backend/app/src/main/java/com/dataagent/app/api/ChatController.java#L43)；[api/ChatService.java:47](../../../backend/app/src/main/java/com/dataagent/app/api/ChatService.java#L47)；[git/GitEditTool.java:17](../../../backend/tool/src/main/java/com/dataagent/tool/git/GitEditTool.java#L17) | AccountService accounts → accountService；ChatService service → chatService；Saver saver → conversationStore；GitRepositoryFactory repositories → repositoryFactory；业务 GitChangeSetService service → changeSetService | 按类型区分同名 service/accounts，所有 Git 工具同改。J/B |
| V31 统一 | [git/GitRepositoryFactory.java:11](../../../backend/tool/src/main/java/com/dataagent/tool/git/GitRepositoryFactory.java#L11)；[git/GitRepository.java:17](../../../backend/tool/src/main/java/com/dataagent/tool/git/GitRepository.java#L17)；[workflow/DbtModelingWorkflow.java:42](../../../backend/app/src/main/java/com/dataagent/app/workflow/DbtModelingWorkflow.java#L42) | GiteaClient gitea → giteaClient；GitChangeSetRepository changes/store → changeSetRepository；Supplier&lt;GitChangeSet&gt; changes → changeSetSupplier；GitChangeSet changes → changeSet | 一个词当前同时表示客户端依赖、仓库接口、供应函数和单个实体；明确类型角色。J/L |
| V32 统一 | [config/ChatConfiguration.java:78](../../../backend/app/src/main/java/com/dataagent/app/config/ChatConfiguration.java#L78)；[workflow/WorkflowChatRuntime.java:49](../../../backend/app/src/main/java/com/dataagent/app/workflow/WorkflowChatRuntime.java#L49)；[workflow/AbstractWorkflowGraph.java:19](../../../backend/runtime/src/main/java/com/dataagent/runtime/workflow/AbstractWorkflowGraph.java#L19) | Supplier&lt;ReactAgent.Builder&gt; agents → agentBuilderFactory；Function&lt;ReactAgent, ReactRunner&gt; runners → reactRunnerFactory | 工厂不是 Agent/Runner 集合。J |
| V33 统一 | [agent/ReactLoop.java:68](../../../backend/runtime/src/main/java/com/dataagent/runtime/agent/ReactLoop.java#L68)；[workflow/WorkflowChatRuntime.java:108](../../../backend/app/src/main/java/com/dataagent/app/workflow/WorkflowChatRuntime.java#L108)；[agent/ReactAgent.java:138](../../../backend/runtime/src/main/java/com/dataagent/runtime/agent/ReactAgent.java#L138) | Consumer&lt;AgentEvent&gt; events → eventConsumer；Sinks.Many&lt;AgentEvent&gt; events/sink → eventSink | 发布回调与缓冲通道区分；测试 List&lt;String&gt; events 按 V57 调整。J/L |
| V34 统一 | [api/ChatService.java:89](../../../backend/app/src/main/java/com/dataagent/app/api/ChatService.java#L89)；[workflow/DbtModelingWorkflow.java:128](../../../backend/app/src/main/java/com/dataagent/app/workflow/DbtModelingWorkflow.java#L128)；[git/GitToolContext.java:27](../../../backend/tool/src/main/java/com/dataagent/tool/git/GitToolContext.java#L27) | Map turn → toolContextValues；GitToolContext turn → gitToolContext；NodeContext ctx/state → nodeContext | turn 不是上下文类型，state 在工作流 lambda 中实际是上下文。J/L |
| V35 统一 | [helper/ConversationTranscript.java:22](../../../backend/runtime/src/main/java/com/dataagent/runtime/helper/ConversationTranscript.java#L22)；[git/GiteaTool.java:20](../../../backend/tool/src/main/java/com/dataagent/tool/git/GiteaTool.java#L20)；[git/GiteaClient.java:46](../../../backend/tool/src/main/java/com/dataagent/tool/git/GiteaClient.java#L46)；[hook/SummarizationHook.java:37](../../../backend/runtime/src/main/java/com/dataagent/runtime/hook/SummarizationHook.java#L37) | JsonMapper/ObjectMapper 的 JSON/json → JSON_MAPPER/jsonMapper；JsonHelper 的 JSON → JSON_HELPER；String JSON → JSON_MEDIA_TYPE；INPUTS → ARGUMENTS_MAPPER；CODE_BLOCKS → CODE_BLOCK_CLEANER | 名字体现对象用途；第三方 JSON 类名不变，不能替换 import 或 JSON.toJSONString。J/L |
| V36 统一 | [git/GitRepository.java:55](../../../backend/tool/src/main/java/com/dataagent/tool/git/GitRepository.java#L55)；[git/GitChangeSetService.java:25](../../../backend/tool/src/main/java/com/dataagent/tool/git/GitChangeSetService.java#L25)；[git/GiteaClient.java:140](../../../backend/tool/src/main/java/com/dataagent/tool/git/GiteaClient.java#L140) | 规范仓库 String repository → repositoryName；String branch → branchName；String commit/head/parent → commitSha/headCommitSha/parentCommitSha；String session → sessionId | 标识与领域对象区分；允许 URL 的入口按 V20 用 repositoryInput。J/L |
| V37 统一 | [git/GiteaClient.java:39](../../../backend/tool/src/main/java/com/dataagent/tool/git/GiteaClient.java#L39)、:146；[git/GitRepository.java:96](../../../backend/tool/src/main/java/com/dataagent/tool/git/GitRepository.java#L96) | Entry.sha → objectSha；Commit.sha/url → commitSha/commitUrl；Snapshot.sha → baseCommitSha | Snapshot 固定底层提交，即使叠加草稿也不是“草稿提交 SHA”；无草稿的输出 JSON 仍是 commitSha。J/W |
| V38 统一 | [git/GiteaClient.java:47](../../../backend/tool/src/main/java/com/dataagent/tool/git/GiteaClient.java#L47)、:196、:300、:371 | METADATA_LIMIT/TREE_LIMIT/BLOB_LIMIT → MAX_METADATA_RESPONSE_BYTES/MAX_TREE_RESPONSE_BYTES/MAX_BLOB_RESPONSE_BYTES；deadline → deadlineNanos；时间 remaining → remainingNanos；BoundedBody.remaining → remainingBytes；HTTP/http → HTTP_CLIENT/httpClient | 不同单位必须区分；limit 在响应体限制参数中用 maxResponseBytes，在分页参数中用 pageSize。J/L |
| V39 优先 | [git/GitText.java:10](../../../backend/tool/src/main/java/com/dataagent/tool/git/GitText.java#L10)、:62；[git/GitChangeSetService.java:93](../../../backend/tool/src/main/java/com/dataagent/tool/git/GitChangeSetService.java#L93)；[git/GitRepository.java:292](../../../backend/tool/src/main/java/com/dataagent/tool/git/GitRepository.java#L292) | PAGE_BYTES 不能全局简单改名；建议分为 MAX_RESPONSE_BYTES 与 MAX_TEXT_CHARS，值均保留 16 * 1024 | 读取/分页按 UTF-8 字节；扫描前缀与 diff substring 当前按 UTF-16 char。只明确既有单位，不顺便改变截断算法；CHAR 名说明是 UTF-16 code unit。J；这是同名常量语义拆分，不是提高/降低限制 |
| V40 统一 | [git/GitText.java:11](../../../backend/tool/src/main/java/com/dataagent/tool/git/GitText.java#L11)、:13、:20、:21、:55、:85 | CONTEXT → MATCH_CONTEXT_CHARS；number → lineNumber；previousCR → previousCarriageReturn；tooLong → prefixTruncated；match 字符串 → matchExcerpt；excerpt 的 match/length → matchStartIndex/matchLength；tail → searchWindowTail | 区分原始行、截断前缀、命中片段与字符位置。J/L |
| V41 统一 | [git/GitRepository.java:102](../../../backend/tool/src/main/java/com/dataagent/tool/git/GitRepository.java#L102)、:120、:217、:221、:286、:328 | directories → directoryEntriesByPath；entries Map → entriesByPath；paths → searchByPath；pending → pendingEntries；Range.total/bytes/next → totalLineCount/returnedBytes/nextLineNumber；Page.limit/rows/seen/bytes/more → pageSize/items/matchedItemCount/estimatedResponseBytes/hasMore | 明确索引、遍历栈和分页统计；seen 包含被 offset 跳过的匹配项，不叫 returnedCount。J/L |

## 6. 局部变量与特定场景补充

| 编号 / 级别 | 位置 | 当前名称 → 建议名称 | 为什么 |
|---|---|---|---|
| V42 优先 | [agent/ReactLoop.java:164](../../../backend/runtime/src/main/java/com/dataagent/runtime/agent/ReactLoop.java#L164)、:167、:170、:199、:221、:283、:308、:375 | batch → toolCallMessage；prefix → completedReceipts；remaining → remainingToolCalls；available 列表 → availableToolCallbacks；declared/availableTools Map → declaredToolsByName/availableToolsByName；unwritten → uncommittedReceipts；subscribed → subscribedRequestsById | 区分批次消息、工具调用列表、回执列表与工具索引；V39 的字符前缀 prefix 不套用此规则。L |
| V43 统一 | [agent/ReactLoop.java:251](../../../backend/runtime/src/main/java/com/dataagent/runtime/agent/ReactLoop.java#L251)、:326、:328、:330、:376、:379、:434 | executedRequest → responseSourceRequest；waiting → suspendedMessages；visible → visibleAssistantMessage；working → displayMessages；accepted → acceptedResponseRequest；effective → effectiveRequest；streamModel.response → aggregatedResponse | 命名体现响应来源、暂停快照与展示消息；不要把可能被拦截器短路的请求称作一定已调用供应商。L |
| V44 统一 | [toolexecutor/ToolBatchExecutor.java:35](../../../backend/runtime/src/main/java/com/dataagent/runtime/toolexecutor/ToolBatchExecutor.java#L35)、:61、:105、:113、:157 | ids → toolCallIds；started → startedAtNanos；lambda next → interceptedInvocation；arguments → argumentsJson；first → firstSkippedIndex | 参数和值的角色清晰；拦截器接口的 next 回调可保留，和这里的 invocation 不同。L |
| V45 统一 | [hook/SummarizationHook.java:39](../../../backend/runtime/src/main/java/com/dataagent/runtime/hook/SummarizationHook.java#L39)、:40、:41、:64、:69、:70、:71、:109、:111 | model → summaryModel；maxTokensBeforeSummary → summaryTriggerTokenCount；messagesToKeep → recentMessagesToKeep；cutoff → summaryEndIndex；history → messagesToSummarize；retained → retainedMessages；facts → summaryFacts；finish → finishReason；changes → parsedSummaryFacts | 明确摘要阈值、输入消息范围和事实对象；方法参数与装配变量同步，外部配置键保留。J/L/B |
| V46 优先 | [api/ConversationViewMapper.java:35](../../../backend/app/src/main/java/com/dataagent/app/api/ConversationViewMapper.java#L35)、:66、:80、:136、:137 | receiptsByRun → receiptsByOriginRunId；receipts → receiptsByAssistantSequence；matched → receiptsByToolCallId；origin → originRunId；sequence → assistantMessageSequence | 三层 Map 的键分别是来源 Run、助手消息序号、工具调用 ID；单个 receipt 可保留。L |
| V47 统一 | [api/ConversationViewMapper.java:36](../../../backend/app/src/main/java/com/dataagent/app/api/ConversationViewMapper.java#L36)、:50、:54、:86 | waitingRun → pendingQuestionRun；hasQuestionCall → containsPendingQuestionCall；waitingForTool → hasPendingToolCall；state → toolDisplayState | waitingRun 初值是兼容旧待答记录时使用的最近完成 Run，并非当前 RUNNING 记录。保留现有选择逻辑，注释说明回退。L |
| V48 统一 | [account/AccountService.java:55](../../../backend/app/src/main/java/com/dataagent/app/account/AccountService.java#L55)、:59、:108、:123、:146、:158；[api/ChatService.java:61](../../../backend/app/src/main/java/com/dataagent/app/api/ChatService.java#L61) | normalized → normalizedUsername / normalizedRepositoryName（分别）；bytes → passwordByteLength；error → credentialErrorMessage；ciphertext → giteaTokenCiphertext（保存仓库配置时）；titles → titlesBySessionId；chat → chatEndpoint；missing → missingEnvironmentVariables | 同名变量按业务拆分；平台令牌分支使用 platformTokenCiphertext。L |
| V49 统一 | [service/CheckpointJson.java:60](../../../backend/persistence/src/main/java/com/dataagent/persistence/service/CheckpointJson.java#L60)、:62、:72、:73、:85、:86；[service/ChatCheckpointService.java:52](../../../backend/persistence/src/main/java/com/dataagent/persistence/service/ChatCheckpointService.java#L52)；[service/HistoryMessageService.java:44](../../../backend/persistence/src/main/java/com/dataagent/persistence/service/HistoryMessageService.java#L44)；[service/MemoryStoreService.java:51](../../../backend/persistence/src/main/java/com/dataagent/persistence/service/MemoryStoreService.java#L51) | prefix → completedReceipts；allowed → allowedToolNames；cleaned → restoredMessages；legacy → legacyToolCallMessage；originRun/originSequence → originRunId/originAssistantMessageSequence；JSON messages 列表 → encodedMessages；历史 Map messages → messagesByRunId；byte[] id → encodedMemoryKeyBytes | 编码对象与业务消息区分；通用编解码方法 json/value/key 在短作用域可保留。L |
| V50 统一 | [metric/DeployedQueryTool.java:38](../../../backend/tool/src/main/java/com/dataagent/tool/metric/DeployedQueryTool.java#L38)、:40、:106、:112、:130；[metric/QueryMetricsTool.java:49](../../../backend/tool/src/main/java/com/dataagent/tool/metric/QueryMetricsTool.java#L49)、:72、:74；[metric/QuerySqlTool.java:16](../../../backend/tool/src/main/java/com/dataagent/tool/metric/QuerySqlTool.java#L16) | tokenForUser → platformTokenProvider；schema → schemaResourceName；build/candidate → buildId/candidateBuildId；deployment → deploymentPath；groupIds → dimensionOptionIdsByPath；identity → dimensionIdentityBytes；id → dimensionOptionId；FIELDS → ALLOWED_ARGUMENT_NAMES | ID 不是构建对象；维度哈希的输入与最终 optionId 区分。指标方法 token 统一 platformToken。J/L |
| V51 统一 | [skills/FileSystemSkillRegistry.java:26](../../../backend/tool/src/main/java/com/dataagent/tool/skills/FileSystemSkillRegistry.java#L26)、:29、:30、:32、:65；[skills/ReadSkillTool.java:25](../../../backend/tool/src/main/java/com/dataagent/tool/skills/ReadSkillTool.java#L25) | skills/discovered → skillsByName/discoveredSkillsByName；root/directory → skillRootDirectory；folders → skillDirectories；file → skillFile；registry → skillRegistry | 是按技能名索引和文件路径。另有一处 var 违反 AGENTS.md，未来调整该声明时使用 Stream&lt;Path&gt; skillDirectories。本文只记录，不修改。J/L |
| V52 统一 | [workflow/StartWorkflowTool.java:20](../../../backend/tool/src/main/java/com/dataagent/tool/workflow/StartWorkflowTool.java#L20)、:25、:65；[chat/AskUserTool.java:45](../../../backend/tool/src/main/java/com/dataagent/tool/chat/AskUserTool.java#L45)、:46 | descriptions/workflows Map → workflowDescriptionsByName/sortedWorkflowDescriptionsByName；schema → inputSchemaJson；WorkflowSelection.workflow/request → workflowName/confirmedRequest；字符串 arguments → argumentsJson；解析 args → arguments | 说明已确认的工作流输入和 JSON 原文；JSON workflow/request 字段保持。J/L/W |
| V53 统一 | [git/GitChangeSetService.java:48](../../../backend/tool/src/main/java/com/dataagent/tool/git/GitChangeSetService.java#L48)、:49、:58、:83、:112、:196；[git/GiteaClient.java:84](../../../backend/tool/src/main/java/com/dataagent/tool/git/GiteaClient.java#L84)、:207 | view → draftSnapshot；current/updated → currentContent/updatedContent；at → matchStartIndex；base 局部 → baseSnapshot；message → commitMessage；before/after 列表 → originalLines/updatedLines；prefix/suffix 计数 → commonPrefixLineCount/commonSuffixLineCount；encoded → encodedBranchName；before/after 快照 → parentSnapshot/commitSnapshot | 同一个词在文件内容、快照、索引中含义不同。L |
| V54 统一 | [workflow/DbtModelingWorkflow.java:72](../../../backend/app/src/main/java/com/dataagent/app/workflow/DbtModelingWorkflow.java#L72)、:89、:132、:163；[workflow/WorkflowChatRuntime.java:129](../../../backend/app/src/main/java/com/dataagent/app/workflow/WorkflowChatRuntime.java#L129) | specAnalyst/developer（Consumer）→ specAnalysisNode/draftDevelopmentNode；captured → capturedDiff；id → approvedChangeSetId；transcript → conversationCheckpoint；current/next → currentWorkflowBinding/nextWorkflowSnapshot | 节点动作不同于 ReactAgent 实例 planner，后者建议 planningAgent；明确批准提交的对象。L |
| V55 统一 | [JsonbTypeHandler.java:15](../../../backend/persistence/src/main/java/com/dataagent/persistence/JsonbTypeHandler.java#L15)、:20、:25；[UuidTypeHandler.java:19](../../../backend/persistence/src/main/java/com/dataagent/persistence/UuidTypeHandler.java#L19)、:24、:29 | index → parameterIndex；ResultSet result → resultSet；String column → columnName；int column → columnIndex | 两种重载的 column 含义不同；框架 override 方法名保持。L |
| V56 统一 | [helper/SummarizationHelper.java:42](../../../backend/runtime/src/main/java/com/dataagent/runtime/helper/SummarizationHelper.java#L42)、:77；[interceptor/SkillsInterceptor.java:31](../../../backend/runtime/src/main/java/com/dataagent/runtime/interceptor/SkillsInterceptor.java#L31)、:35、:47、:48 | json → jsonMapper；tokens → estimatedTokenCount；callbacks → toolCallbacks；skills 列表 → skillCatalog；system/enhanced → systemMessage/enhancedSystemMessage | 显式说明 token 是估算、目录不含技能正文。L |
| V57 统一 | [extension/ExtensionLayerTest.java:56](../../../backend/runtime/src/test/java/com/dataagent/runtime/extension/ExtensionLayerTest.java#L56)、:135、:150、:162、:184、:196、:212；[toolexecutor/ToolBatchExecutorTest.java:41](../../../backend/runtime/src/test/java/com/dataagent/runtime/toolexecutor/ToolBatchExecutorTest.java#L41)、:73、:282、:306；[service/PendingToolBatchCodecTest.java:25](../../../backend/persistence/src/test/java/com/dataagent/persistence/service/PendingToolBatchCodecTest.java#L25)、:84、:87 | nested → originalItems；captured → capturedRequest；firstModel/secondModel → firstModelInterceptor/secondModelInterceptor；firstTool/secondTool（Interceptor）→ firstToolInterceptor/secondToolInterceptor；part → toolReceipt；events → lifecycleEvents；tools/map → toolsByName；ToolHandler.input → argumentsJson；SEARCH/ASK/READ → SEARCH_CALL/ASK_USER_CALL/READ_CALL；react/legacy → legacyReactStateJson/legacyWorkflowSnapshotJson | 测试仍保留 expected/actual、stubTool、firstTool（真实 ToolCallback）等易懂名字；不要误改测试顺序语义。J/L |

## 7. 保留项与避免过度统一

- ReactAgent、ReactLoop、AgentState、ModelRequest、ToolInvocation、ToolBatchExecutor、ToolCallLifecycle、ConversationTranscript、GitRepository、GitText、FileSystemSkillRegistry、SkillMetadata、DbtModelingWorkflow 等主体名称已经能够描述职责；除表内明确子项，不另改一遍。
- PendingToolBatch、PendingQuestion、QuestionReply、Checkpoint、CheckpointState、ConversationRun、ConversationSummary、ConversationSnapshot、WorkflowSnapshot、WorkflowBinding 保留类型名；调整的是确有含混的组件。
- AccountIdentity 与 AccountPrincipal 分别是内部账号标识和认证主体，不合并；UserAccountEntity 不强行改成 AccountEntity。
- GitChangeSet.FileChange、GitChangeSet.Status、CalculateTool.ArithmeticOperation、ModelRequest.Builder、ReactAgent.Builder 保留；同属局部清楚的概念。ToolCallOutcome.Status 的调整是为明确“回执提交终态”，不是要求所有嵌套 Status 都加长。
- ApiError、ChatRequest、ChatConfigResponse、ChatToolDescriptor、ConversationTitleRequest、CsrfResponse、MemoryResponse 保留类型名；工具参数字段 oldText/newText、startLine/endLine、startDate/endDate、path、query 在专属参数对象里可保留。
- Mapper 类、UUID/JSONB TypeHandler 主体、已有异常 Exception 类型、3 个现有测试主类保留（测试未强制按单一被测类重命名，两个测试覆盖多个协作类型）。
- 短方法的 row/entity、纯编解码的 value/key/item、比较器 left/right、简单循环 i、未使用 lambda 参数 ignored 均可保留。不改为全限定领域名，不统一为无意义的 data/result。
- 不改包结构，不更改 Java 变量声明为 var；不把本次命名审查扩展为防御性编程、死代码或运行时缺陷清理。

## 8. 兼容性约束与实施边界

这是为后续改名提出的默认处理方案，不是当前已经执行的迁移。

| 边界 | 具体涉及 | 后续处理要求 |
|---|---|---|
| HTTP / SSE | ChatRequest.feedback；AgentEvent.type/iteration/tool/status；AgentToolCall.result/error；账号配置 repository/token/tokenConfigured/expectedVersion；PendingQuestion 和 QuestionReply 字段 | Java 名可以变化，但通过当前 JSON 框架支持的映射保留旧属性。验证序列化和反序列化，不只测 getter。前端 api.ts、RepositorySettings.tsx 已直接使用旧键 |
| 工具 schema | 十个 Input、日期/计算工具入参、MemoryTools、StartWorkflowTool | 改 record 类型名不应顺便改字段契约；检查生成 schema 的 properties、required、枚举值。ReadSkillTool 的 skill_name 映射保留 |
| 工具注册名 | startWorkFlow、getMemory、saveMemory 与多数 snake_case 混用 | 作为外部协议命名债务记录；本轮建议保留这些值。改成 start_workflow/get_memory/save_memory 会涉及历史 tool call、恢复工具范围及提示词，应另做协议迁移，不能按 Java 常量符号改名顺手替换 |
| JSON 编解码 | CheckpointJsonCodec、WorkflowInstanceStore 的显式 JSONObject.of/get 键；PendingQuestion、QuestionReply、WorkflowUserAnswer 的自动映射 | 显式键仍使用 completedPrefix、originAssistantSequence、node、visitId、data、activeReact、pending、iterations、pendingBatch。自动映射部分用现有 Fastjson2 与 Jackson 各自支持的注解/显式编解码固定旧键；不能假定一种注解兼容两套库 |
| 消息 metadata | assistantMessageSequence、runtime.toolOriginRun、旧 runtime.completedToolPrefix 等 | 改常量 Java 名，保持字符串值和既有兼容读取；不要删除旧数据支持 |
| MyBatis | deleted、*Json、memoryKeyHash、workflowName 等字段 | 显式保留 TableField/TableId 列名和现有 typeHandler、jdbcType、insertStrategy、updateStrategy、TableLogic；Mapper 内 #{id}、#{idHash}、#{repository} 等 OGNL 占位符按新 Java 属性改，SQL 列名不改 |
| 配置绑定 | app.chat.model/provider/max-iterations/providers、summary.max-tokens 等 | 不直接改 ConfigurationProperties 绑定属性名。保留既有配置 Bean 属性，通过内部变量/参数用词统一；这些字段的最终 Java 改名暂缓，直到有不破坏旧键的明确绑定设计。不新增两套同时可写的别名字段 |
| Bean 与启动 | 表级 Service 改名、SkillsInterceptor、MemoryTools、AgentApplication | 检查默认 Bean 名、显式 @Service 名、@Bean 方法名、限定名引用及启动配置；名字冲突已显式消解的 gitChangeSetPersistenceService 保持 |
| 记忆键 | MemoryStoreService.MemoryKey | namespace/key 字段名及 @JsonPropertyOrder、Base64/SHA-256 算法不变；否则老记忆无法按同一个哈希检索 |
| 文本限制 | PAGE_BYTES 拆分 | 字节分支仍按字节，字符分支仍按 UTF-16 单元；另行修正算法需要新的行为变更范围 |

源代码引用也要跟随：构造器、record 访问器、Lombok getter/setter、Builder fluent 方法、方法引用、测试、日志中的类型描述，以及仍描述当前代码的项目文档。历史设计文档保留其历史表述，不做无差别替换。异常消息、错误码、枚举成员、业务数据 Map 键不属于 Java 符号，不能混在全局替换里。

## 9. 建议批次与验收方式

这部分是审查后的落地顺序建议，不替代用户批准后的实施计划。

1. **先消除业务歧义**：T01、T03、T06、T10—T14，V01—V12、V20—V26、V39。先对齐正在进行的运行时简化工作，确认最后保留的类型。
2. **再统一内部风格**：表级服务后缀、依赖字段、工具参数 record 名、局部变量和集合索引。按模块分批，用 IDE 符号重命名；不靠全局文本替换。
3. **最后处理跨边界 Java 字段**：先固定旧 JSON/数据库/schema 名，再改 Java 符号。ConfigurationProperties 字段按第 8 节暂缓，不把旧配置不可用当作可接受的纯改名结果。
4. **验证**：编译整个 Maven 聚合工程；运行现有 ToolBatchExecutorTest、ExtensionLayerTest、PendingToolBatchCodecTest。涉及字段映射时补充有价值的旧请求/旧快照读取、往返序列化、MyBatis 查询及逻辑删除验证；涉及 Bean 时验证应用上下文加载。仅局部变量改名不新增镜像式测试。
5. **验收**：旧公开 JSON/schema/metadata/SQL 列名保持；旧普通聊天和工作流待答快照可恢复；工具调用与前序回执位置不变；记忆键哈希不变；源码不新增 var；差异只包含命名、必要映射及关联说明。

本次文档验证只检查文件覆盖、源文件位置、建议与实际声明/用法的一致性、文档链接和差异范围。没有运行 Maven，也不据此宣称项目当前可以编译或测试通过。

## 10. 留给后续实施者的判断

- 根据模块改名批次处理 import、访问器和 Bean 装配；不为一次使用抽取新层。
- 现有简化设计若删除某个类，跳过该类改名并更新清单，不保留废弃壳。
- 同名变量必须逐作用域核对，特别是 state、context、model、changes、pending、prefix、sequence、version、token。
- 若发现必须改变公开协议或存储格式才能实施某项建议，暂缓该项并提出独立迁移方案；不能悄悄改变行为。
- 本文提议的目标名称可以在审阅时调整；只选定“全面统一风格”不等于已经批准全部具体改名。

## 附录：逐文件审查覆盖

下表是扫描时的全部 Java 源文件及其命名类型。生产路径以 backend/&lt;模块&gt;/src/main/java/com/dataagent/&lt;模块&gt;/ 为根，测试以对应 src/test/java/ 为根。行号和类型列表来自源码声明扫描；它用于核对覆盖，具体调整项以正文清单为准。未列入正文的类型名按第 7 节保留，不表示该文件中的所有变量都需要改名。


### model（30 个文件）

| 文件 | 已检查的命名类型（类型:名称@行号） |
|---|---|
| [account/AccountFailure.java](../../../backend/model/src/main/java/com/dataagent/model/account/AccountFailure.java) | class: AccountFailure @4 |
| [account/AccountIdentity.java](../../../backend/model/src/main/java/com/dataagent/model/account/AccountIdentity.java) | record: AccountIdentity @7 |
| [account/AccountToolContext.java](../../../backend/model/src/main/java/com/dataagent/model/account/AccountToolContext.java) | record: AccountToolContext @6 |
| [agent/AgentEvent.java](../../../backend/model/src/main/java/com/dataagent/model/agent/AgentEvent.java) | class: AgentEvent @14 |
| [agent/AgentEventTypeEnum.java](../../../backend/model/src/main/java/com/dataagent/model/agent/AgentEventTypeEnum.java) | enum: AgentEventTypeEnum @6 |
| [agent/AgentRunContext.java](../../../backend/model/src/main/java/com/dataagent/model/agent/AgentRunContext.java) | record: AgentRunContext @10 |
| [agent/AgentTerminalStatus.java](../../../backend/model/src/main/java/com/dataagent/model/agent/AgentTerminalStatus.java) | enum: AgentTerminalStatus @6 |
| [agent/AgentToolCall.java](../../../backend/model/src/main/java/com/dataagent/model/agent/AgentToolCall.java) | class: AgentToolCall @12 |
| [api/ApiError.java](../../../backend/model/src/main/java/com/dataagent/model/api/ApiError.java) | class: ApiError @11 |
| [api/ChatConfigResponse.java](../../../backend/model/src/main/java/com/dataagent/model/api/ChatConfigResponse.java) | class: ChatConfigResponse @14 |
| [api/ChatRequest.java](../../../backend/model/src/main/java/com/dataagent/model/api/ChatRequest.java) | class: ChatRequest @16 |
| [api/ChatToolDescriptor.java](../../../backend/model/src/main/java/com/dataagent/model/api/ChatToolDescriptor.java) | class: ChatToolDescriptor @11 |
| [api/ConversationTitleRequest.java](../../../backend/model/src/main/java/com/dataagent/model/api/ConversationTitleRequest.java) | record: ConversationTitleRequest @8 |
| [chat/PendingQuestion.java](../../../backend/model/src/main/java/com/dataagent/model/chat/PendingQuestion.java) | record: PendingQuestion @7 |
| [chat/PendingToolBatch.java](../../../backend/model/src/main/java/com/dataagent/model/chat/PendingToolBatch.java) | record: PendingToolBatch @17 |
| [chat/QuestionReply.java](../../../backend/model/src/main/java/com/dataagent/model/chat/QuestionReply.java) | record: QuestionReply @6 |
| [config/ChatProperties.java](../../../backend/model/src/main/java/com/dataagent/model/config/ChatProperties.java) | class: ChatProperties @18；enum: Protocol @41；record: ModelEndpoint @43 |
| [config/SummaryModelProperties.java](../../../backend/model/src/main/java/com/dataagent/model/config/SummaryModelProperties.java) | class: SummaryModelProperties @10 |
| [git/GitChangeSet.java](../../../backend/model/src/main/java/com/dataagent/model/git/GitChangeSet.java) | class: GitChangeSet @9；enum: Status @10；record: FileChange @24 |
| [git/GitChangeSetRepository.java](../../../backend/model/src/main/java/com/dataagent/model/git/GitChangeSetRepository.java) | interface: GitChangeSetRepository @6 |
| [memory/MemoryStore.java](../../../backend/model/src/main/java/com/dataagent/model/memory/MemoryStore.java) | interface: MemoryStore @8 |
| [persistence/Checkpoint.java](../../../backend/model/src/main/java/com/dataagent/model/persistence/Checkpoint.java) | record: Checkpoint @6 |
| [persistence/CheckpointState.java](../../../backend/model/src/main/java/com/dataagent/model/persistence/CheckpointState.java) | record: CheckpointState @13；record: SystemState @23 |
| [persistence/ConversationRun.java](../../../backend/model/src/main/java/com/dataagent/model/persistence/ConversationRun.java) | class: ConversationRun @14 |
| [persistence/ConversationRunStatus.java](../../../backend/model/src/main/java/com/dataagent/model/persistence/ConversationRunStatus.java) | enum: ConversationRunStatus @4 |
| [persistence/ConversationSnapshot.java](../../../backend/model/src/main/java/com/dataagent/model/persistence/ConversationSnapshot.java) | class: ConversationSnapshot @14 |
| [persistence/ConversationSummary.java](../../../backend/model/src/main/java/com/dataagent/model/persistence/ConversationSummary.java) | class: ConversationSummary @13 |
| [persistence/RunStartContext.java](../../../backend/model/src/main/java/com/dataagent/model/persistence/RunStartContext.java) | class: RunStartContext @12 |
| [workflow/WorkflowBinding.java](../../../backend/model/src/main/java/com/dataagent/model/workflow/WorkflowBinding.java) | record: WorkflowBinding @4 |
| [workflow/WorkflowSnapshot.java](../../../backend/model/src/main/java/com/dataagent/model/workflow/WorkflowSnapshot.java) | record: WorkflowSnapshot @14；record: ReactFrame @31；record: Answer @37 |

### runtime（37 个文件）

| 文件 | 已检查的命名类型（类型:名称@行号） |
|---|---|
| [agent/AgentState.java](../../../backend/runtime/src/main/java/com/dataagent/runtime/agent/AgentState.java) | class: AgentState @16 |
| [agent/ModelCallHandler.java](../../../backend/runtime/src/main/java/com/dataagent/runtime/agent/ModelCallHandler.java) | interface: ModelCallHandler @8 |
| [agent/ModelRequest.java](../../../backend/runtime/src/main/java/com/dataagent/runtime/agent/ModelRequest.java) | class: ModelRequest @15；class: Builder @92 |
| [agent/ReactAgent.java](../../../backend/runtime/src/main/java/com/dataagent/runtime/agent/ReactAgent.java) | class: ReactAgent @42；interface: WorkflowStarter @208；class: Builder @218 |
| [agent/ReactIterationLimitException.java](../../../backend/runtime/src/main/java/com/dataagent/runtime/agent/ReactIterationLimitException.java) | class: ReactIterationLimitException @4 |
| [agent/ReactLoop.java](../../../backend/runtime/src/main/java/com/dataagent/runtime/agent/ReactLoop.java) | class: ReactLoop @60；record: BatchLocation @240；record: Outcome @242 |
| [agent/ToolScopeChangedException.java](../../../backend/runtime/src/main/java/com/dataagent/runtime/agent/ToolScopeChangedException.java) | class: ToolScopeChangedException @4 |
| [helper/AgentRunHelper.java](../../../backend/runtime/src/main/java/com/dataagent/runtime/helper/AgentRunHelper.java) | class: AgentRunHelper @20 |
| [helper/ConversationTranscript.java](../../../backend/runtime/src/main/java/com/dataagent/runtime/helper/ConversationTranscript.java) | class: ConversationTranscript @21 |
| [helper/SummarizationHelper.java](../../../backend/runtime/src/main/java/com/dataagent/runtime/helper/SummarizationHelper.java) | class: SummarizationHelper @23 |
| [helper/ToolBatchProgress.java](../../../backend/runtime/src/main/java/com/dataagent/runtime/helper/ToolBatchProgress.java) | record: ToolBatchProgress @13 |
| [hook/AgentHook.java](../../../backend/runtime/src/main/java/com/dataagent/runtime/hook/AgentHook.java) | interface: AgentHook @7 |
| [hook/Hook.java](../../../backend/runtime/src/main/java/com/dataagent/runtime/hook/Hook.java) | interface: Hook @4 |
| [hook/ModelHook.java](../../../backend/runtime/src/main/java/com/dataagent/runtime/hook/ModelHook.java) | interface: ModelHook @8 |
| [hook/SummarizationHook.java](../../../backend/runtime/src/main/java/com/dataagent/runtime/hook/SummarizationHook.java) | class: SummarizationHook @30 |
| [interceptor/Interceptor.java](../../../backend/runtime/src/main/java/com/dataagent/runtime/interceptor/Interceptor.java) | interface: Interceptor @4 |
| [interceptor/InterceptorChain.java](../../../backend/runtime/src/main/java/com/dataagent/runtime/interceptor/InterceptorChain.java) | class: InterceptorChain @8 |
| [interceptor/ModelInterceptor.java](../../../backend/runtime/src/main/java/com/dataagent/runtime/interceptor/ModelInterceptor.java) | interface: ModelInterceptor @9 |
| [interceptor/SkillsInterceptor.java](../../../backend/runtime/src/main/java/com/dataagent/runtime/interceptor/SkillsInterceptor.java) | class: SkillsInterceptor @18 |
| [interceptor/ToolCallHandler.java](../../../backend/runtime/src/main/java/com/dataagent/runtime/interceptor/ToolCallHandler.java) | interface: ToolCallHandler @8 |
| [interceptor/ToolInterceptor.java](../../../backend/runtime/src/main/java/com/dataagent/runtime/interceptor/ToolInterceptor.java) | interface: ToolInterceptor @7 |
| [persistence/ActiveConversationRunException.java](../../../backend/runtime/src/main/java/com/dataagent/runtime/persistence/ActiveConversationRunException.java) | class: ActiveConversationRunException @4 |
| [persistence/CheckpointSaver.java](../../../backend/runtime/src/main/java/com/dataagent/runtime/persistence/CheckpointSaver.java) | interface: CheckpointSaver @10 |
| [persistence/Saver.java](../../../backend/runtime/src/main/java/com/dataagent/runtime/persistence/Saver.java) | interface: Saver @21 |
| [toolexecutor/StaleQuestionReplyException.java](../../../backend/runtime/src/main/java/com/dataagent/runtime/toolexecutor/StaleQuestionReplyException.java) | class: StaleQuestionReplyException @3 |
| [toolexecutor/ToolBatchExecutor.java](../../../backend/runtime/src/main/java/com/dataagent/runtime/toolexecutor/ToolBatchExecutor.java) | class: ToolBatchExecutor @31 |
| [toolexecutor/ToolBatchOutcome.java](../../../backend/runtime/src/main/java/com/dataagent/runtime/toolexecutor/ToolBatchOutcome.java) | interface: ToolBatchOutcome @10；record: Completed @13；record: NeedUserInput @20；record: StartWorkflow @30 |
| [toolexecutor/ToolCallLifecycle.java](../../../backend/runtime/src/main/java/com/dataagent/runtime/toolexecutor/ToolCallLifecycle.java) | record: ToolCallLifecycle @9 |
| [toolexecutor/ToolCallLifecycleListener.java](../../../backend/runtime/src/main/java/com/dataagent/runtime/toolexecutor/ToolCallLifecycleListener.java) | interface: ToolCallLifecycleListener @4 |
| [toolexecutor/ToolCallOutcome.java](../../../backend/runtime/src/main/java/com/dataagent/runtime/toolexecutor/ToolCallOutcome.java) | record: ToolCallOutcome @6；enum: Status @14 |
| [toolexecutor/ToolInvocation.java](../../../backend/runtime/src/main/java/com/dataagent/runtime/toolexecutor/ToolInvocation.java) | record: ToolInvocation @8 |
| [workflow/AbstractWorkflowGraph.java](../../../backend/runtime/src/main/java/com/dataagent/runtime/workflow/AbstractWorkflowGraph.java) | class: AbstractWorkflowGraph @8 |
| [workflow/NodeContext.java](../../../backend/runtime/src/main/java/com/dataagent/runtime/workflow/NodeContext.java) | class: NodeContext @16；class: Paused @93；interface: ReactRunner @97；record: ReactResult @101 |
| [workflow/WorkflowDriver.java](../../../backend/runtime/src/main/java/com/dataagent/runtime/workflow/WorkflowDriver.java) | class: WorkflowDriver @10 |
| [workflow/WorkflowGraph.java](../../../backend/runtime/src/main/java/com/dataagent/runtime/workflow/WorkflowGraph.java) | class: WorkflowGraph @11 |
| [〔测试〕extension/ExtensionLayerTest.java](../../../backend/runtime/src/test/java/com/dataagent/runtime/extension/ExtensionLayerTest.java) | class: ExtensionLayerTest @48 |
| [〔测试〕toolexecutor/ToolBatchExecutorTest.java](../../../backend/runtime/src/test/java/com/dataagent/runtime/toolexecutor/ToolBatchExecutorTest.java) | class: ToolBatchExecutorTest @33；interface: ToolHandler @281 |

### persistence（36 个文件）

| 文件 | 已检查的命名类型（类型:名称@行号） |
|---|---|
| [entity/BaseEntity.java](../../../backend/persistence/src/main/java/com/dataagent/persistence/entity/BaseEntity.java) | class: BaseEntity @15 |
| [entity/ChatCheckpointEntity.java](../../../backend/persistence/src/main/java/com/dataagent/persistence/entity/ChatCheckpointEntity.java) | class: ChatCheckpointEntity @16 |
| [entity/ChatRunEntity.java](../../../backend/persistence/src/main/java/com/dataagent/persistence/entity/ChatRunEntity.java) | class: ChatRunEntity @17 |
| [entity/ChatSessionEntity.java](../../../backend/persistence/src/main/java/com/dataagent/persistence/entity/ChatSessionEntity.java) | class: ChatSessionEntity @13 |
| [entity/GitChangeSetEntity.java](../../../backend/persistence/src/main/java/com/dataagent/persistence/entity/GitChangeSetEntity.java) | class: GitChangeSetEntity @14 |
| [entity/GitFileChangeEntity.java](../../../backend/persistence/src/main/java/com/dataagent/persistence/entity/GitFileChangeEntity.java) | class: GitFileChangeEntity @15 |
| [entity/HistoryMessageEntity.java](../../../backend/persistence/src/main/java/com/dataagent/persistence/entity/HistoryMessageEntity.java) | class: HistoryMessageEntity @17 |
| [entity/MemoryItemEntity.java](../../../backend/persistence/src/main/java/com/dataagent/persistence/entity/MemoryItemEntity.java) | class: MemoryItemEntity @18 |
| [entity/UserAccountEntity.java](../../../backend/persistence/src/main/java/com/dataagent/persistence/entity/UserAccountEntity.java) | class: UserAccountEntity @21 |
| [entity/UserRepositoryConfigEntity.java](../../../backend/persistence/src/main/java/com/dataagent/persistence/entity/UserRepositoryConfigEntity.java) | class: UserRepositoryConfigEntity @19 |
| [entity/WorkflowInstanceEntity.java](../../../backend/persistence/src/main/java/com/dataagent/persistence/entity/WorkflowInstanceEntity.java) | class: WorkflowInstanceEntity @17 |
| [JsonbTypeHandler.java](../../../backend/persistence/src/main/java/com/dataagent/persistence/JsonbTypeHandler.java) | class: JsonbTypeHandler @13 |
| [mapper/ChatCheckpointMapper.java](../../../backend/persistence/src/main/java/com/dataagent/persistence/mapper/ChatCheckpointMapper.java) | interface: ChatCheckpointMapper @8 |
| [mapper/ChatRunMapper.java](../../../backend/persistence/src/main/java/com/dataagent/persistence/mapper/ChatRunMapper.java) | interface: ChatRunMapper @8 |
| [mapper/ChatSessionMapper.java](../../../backend/persistence/src/main/java/com/dataagent/persistence/mapper/ChatSessionMapper.java) | interface: ChatSessionMapper @13 |
| [mapper/GitChangeSetMapper.java](../../../backend/persistence/src/main/java/com/dataagent/persistence/mapper/GitChangeSetMapper.java) | interface: GitChangeSetMapper @9 |
| [mapper/GitFileChangeMapper.java](../../../backend/persistence/src/main/java/com/dataagent/persistence/mapper/GitFileChangeMapper.java) | interface: GitFileChangeMapper @8 |
| [mapper/HistoryMessageMapper.java](../../../backend/persistence/src/main/java/com/dataagent/persistence/mapper/HistoryMessageMapper.java) | interface: HistoryMessageMapper @8 |
| [mapper/MemoryItemMapper.java](../../../backend/persistence/src/main/java/com/dataagent/persistence/mapper/MemoryItemMapper.java) | interface: MemoryItemMapper @9 |
| [mapper/UserAccountMapper.java](../../../backend/persistence/src/main/java/com/dataagent/persistence/mapper/UserAccountMapper.java) | interface: UserAccountMapper @8 |
| [mapper/UserRepositoryConfigMapper.java](../../../backend/persistence/src/main/java/com/dataagent/persistence/mapper/UserRepositoryConfigMapper.java) | interface: UserRepositoryConfigMapper @8 |
| [mapper/WorkflowInstanceMapper.java](../../../backend/persistence/src/main/java/com/dataagent/persistence/mapper/WorkflowInstanceMapper.java) | interface: WorkflowInstanceMapper @8 |
| [service/ChatCheckpointService.java](../../../backend/persistence/src/main/java/com/dataagent/persistence/service/ChatCheckpointService.java) | class: ChatCheckpointService @24 |
| [service/ChatRunService.java](../../../backend/persistence/src/main/java/com/dataagent/persistence/service/ChatRunService.java) | class: ChatRunService @14 |
| [service/ChatSessionService.java](../../../backend/persistence/src/main/java/com/dataagent/persistence/service/ChatSessionService.java) | class: ChatSessionService @16 |
| [service/CheckpointJson.java](../../../backend/persistence/src/main/java/com/dataagent/persistence/service/CheckpointJson.java) | class: CheckpointJson @37；record: RestoredPending @47 |
| [service/GitChangeSetService.java](../../../backend/persistence/src/main/java/com/dataagent/persistence/service/GitChangeSetService.java) | class: GitChangeSetService @13 |
| [service/GitChangeSetStore.java](../../../backend/persistence/src/main/java/com/dataagent/persistence/service/GitChangeSetStore.java) | class: GitChangeSetStore @22 |
| [service/GitFileChangeService.java](../../../backend/persistence/src/main/java/com/dataagent/persistence/service/GitFileChangeService.java) | class: GitFileChangeService @17 |
| [service/HistoryMessageService.java](../../../backend/persistence/src/main/java/com/dataagent/persistence/service/HistoryMessageService.java) | class: HistoryMessageService @26 |
| [service/MemoryStoreService.java](../../../backend/persistence/src/main/java/com/dataagent/persistence/service/MemoryStoreService.java) | class: MemoryStoreService @25；record: MemoryKey @66 |
| [service/UserAccountService.java](../../../backend/persistence/src/main/java/com/dataagent/persistence/service/UserAccountService.java) | class: UserAccountService @13 |
| [service/UserRepositoryConfigService.java](../../../backend/persistence/src/main/java/com/dataagent/persistence/service/UserRepositoryConfigService.java) | class: UserRepositoryConfigService @12 |
| [service/WorkflowStore.java](../../../backend/persistence/src/main/java/com/dataagent/persistence/service/WorkflowStore.java) | class: WorkflowStore @27 |
| [UuidTypeHandler.java](../../../backend/persistence/src/main/java/com/dataagent/persistence/UuidTypeHandler.java) | class: UuidTypeHandler @17 |
| [〔测试〕service/PendingToolBatchCodecTest.java](../../../backend/persistence/src/test/java/com/dataagent/persistence/service/PendingToolBatchCodecTest.java) | class: PendingToolBatchCodecTest @23 |

### tool（29 个文件）

| 文件 | 已检查的命名类型（类型:名称@行号） |
|---|---|
| [CalculateTool.java](../../../backend/tool/src/main/java/com/dataagent/tool/CalculateTool.java) | class: CalculateTool @16；enum: ArithmeticOperation @22；record: Calculation @24 |
| [chat/AskUserTool.java](../../../backend/tool/src/main/java/com/dataagent/tool/chat/AskUserTool.java) | class: AskUserTool @14 |
| [ConvertTimeZoneTool.java](../../../backend/tool/src/main/java/com/dataagent/tool/ConvertTimeZoneTool.java) | class: ConvertTimeZoneTool @17；record: TimeZoneQuery @29 |
| [CurrentTimeTool.java](../../../backend/tool/src/main/java/com/dataagent/tool/CurrentTimeTool.java) | class: CurrentTimeTool @17；record: TimeQuery @26 |
| [DaysBetweenTool.java](../../../backend/tool/src/main/java/com/dataagent/tool/DaysBetweenTool.java) | class: DaysBetweenTool @16；record: DateRange @28 |
| [git/GitBeginEditTool.java](../../../backend/tool/src/main/java/com/dataagent/tool/git/GitBeginEditTool.java) | class: GitBeginEditTool @9；record: Input @11 |
| [git/GitBranchesTool.java](../../../backend/tool/src/main/java/com/dataagent/tool/git/GitBranchesTool.java) | class: GitBranchesTool @12；record: Input @14 |
| [git/GitChangeSetService.java](../../../backend/tool/src/main/java/com/dataagent/tool/git/GitChangeSetService.java) | class: GitChangeSetService @23 |
| [git/GitCommitTool.java](../../../backend/tool/src/main/java/com/dataagent/tool/git/GitCommitTool.java) | class: GitCommitTool @9；record: Input @11 |
| [git/GitDiffTool.java](../../../backend/tool/src/main/java/com/dataagent/tool/git/GitDiffTool.java) | class: GitDiffTool @10；record: Input @12 |
| [git/GitDiscardTool.java](../../../backend/tool/src/main/java/com/dataagent/tool/git/GitDiscardTool.java) | class: GitDiscardTool @10；record: Input @12 |
| [git/GiteaClient.java](../../../backend/tool/src/main/java/com/dataagent/tool/git/GiteaClient.java) | class: GiteaClient @38；record: Entry @39；record: Commit @146；class: BoundedBody @369 |
| [git/GiteaTool.java](../../../backend/tool/src/main/java/com/dataagent/tool/git/GiteaTool.java) | class: GiteaTool @19 |
| [git/GitEditTool.java](../../../backend/tool/src/main/java/com/dataagent/tool/git/GitEditTool.java) | class: GitEditTool @10；record: Input @12 |
| [git/GitListTool.java](../../../backend/tool/src/main/java/com/dataagent/tool/git/GitListTool.java) | class: GitListTool @12；record: Input @14 |
| [git/GitReadTool.java](../../../backend/tool/src/main/java/com/dataagent/tool/git/GitReadTool.java) | class: GitReadTool @12；record: Input @14 |
| [git/GitRepository.java](../../../backend/tool/src/main/java/com/dataagent/tool/git/GitRepository.java) | class: GitRepository @14；record: Target @53；class: Failure @79；class: Snapshot @95；class: Context @249；class: Range @284；class: Page @327 |
| [git/GitRepositoryFactory.java](../../../backend/tool/src/main/java/com/dataagent/tool/git/GitRepositoryFactory.java) | class: GitRepositoryFactory @10 |
| [git/GitSearchTool.java](../../../backend/tool/src/main/java/com/dataagent/tool/git/GitSearchTool.java) | class: GitSearchTool @12；record: Input @14 |
| [git/GitText.java](../../../backend/tool/src/main/java/com/dataagent/tool/git/GitText.java) | class: GitText @9；record: Line @13；class: LineBuffer @52 |
| [git/GitToolContext.java](../../../backend/tool/src/main/java/com/dataagent/tool/git/GitToolContext.java) | class: GitToolContext @10 |
| [memory/MemoryTools.java](../../../backend/tool/src/main/java/com/dataagent/tool/memory/MemoryTools.java) | class: MemoryTools @16；record: GetMemoryRequest @17；record: SaveMemoryRequest @18；record: MemoryResponse @19 |
| [metric/DeployedQueryTool.java](../../../backend/tool/src/main/java/com/dataagent/tool/metric/DeployedQueryTool.java) | class: DeployedQueryTool @31 |
| [metric/QueryMetricsTool.java](../../../backend/tool/src/main/java/com/dataagent/tool/metric/QueryMetricsTool.java) | class: QueryMetricsTool @21 |
| [metric/QuerySqlTool.java](../../../backend/tool/src/main/java/com/dataagent/tool/metric/QuerySqlTool.java) | class: QuerySqlTool @15 |
| [skills/FileSystemSkillRegistry.java](../../../backend/tool/src/main/java/com/dataagent/tool/skills/FileSystemSkillRegistry.java) | class: FileSystemSkillRegistry @22 |
| [skills/ReadSkillTool.java](../../../backend/tool/src/main/java/com/dataagent/tool/skills/ReadSkillTool.java) | class: ReadSkillTool @19；record: Input @27 |
| [skills/SkillMetadata.java](../../../backend/tool/src/main/java/com/dataagent/tool/skills/SkillMetadata.java) | record: SkillMetadata @6 |
| [workflow/StartWorkflowTool.java](../../../backend/tool/src/main/java/com/dataagent/tool/workflow/StartWorkflowTool.java) | class: StartWorkflowTool @14；record: WorkflowSelection @65 |

### app（18 个文件）

| 文件 | 已检查的命名类型（类型:名称@行号） |
|---|---|
| [account/AccountController.java](../../../backend/app/src/main/java/com/dataagent/app/account/AccountController.java) | class: AccountController @20；record: ConfigurationRequest @21；record: PlatformTokenRequest @29 |
| [account/AccountExceptionHandler.java](../../../backend/app/src/main/java/com/dataagent/app/account/AccountExceptionHandler.java) | class: AccountExceptionHandler @18 |
| [account/AccountPrincipal.java](../../../backend/app/src/main/java/com/dataagent/app/account/AccountPrincipal.java) | class: AccountPrincipal @9 |
| [account/AccountService.java](../../../backend/app/src/main/java/com/dataagent/app/account/AccountService.java) | class: AccountService @38；record: Identity @39；record: RepositoryConfiguration @40；record: Blocker @42；class: ConfigurationBlocked @207 |
| [account/AuthenticationController.java](../../../backend/app/src/main/java/com/dataagent/app/account/AuthenticationController.java) | class: AuthenticationController @18；record: Registration @19；record: CsrfResponse @22 |
| [account/TokenCipher.java](../../../backend/app/src/main/java/com/dataagent/app/account/TokenCipher.java) | class: TokenCipher @19 |
| [api/ChatController.java](../../../backend/app/src/main/java/com/dataagent/app/api/ChatController.java) | class: ChatController @40 |
| [api/ChatExceptionHandler.java](../../../backend/app/src/main/java/com/dataagent/app/api/ChatExceptionHandler.java) | class: ChatExceptionHandler @23 |
| [api/ChatService.java](../../../backend/app/src/main/java/com/dataagent/app/api/ChatService.java) | class: ChatService @38 |
| [api/ConversationViewMapper.java](../../../backend/app/src/main/java/com/dataagent/app/api/ConversationViewMapper.java) | class: ConversationViewMapper @21 |
| [config/ChatConfiguration.java](../../../backend/app/src/main/java/com/dataagent/app/config/ChatConfiguration.java) | class: ChatConfiguration @45 |
| [PostgresSaver.java](../../../backend/app/src/main/java/com/dataagent/app/PostgresSaver.java) | class: PostgresSaver @54 |
| [RuntimeImplApplication.java](../../../backend/app/src/main/java/com/dataagent/app/RuntimeImplApplication.java) | class: RuntimeImplApplication @11 |
| [security/AccountUserDetailsService.java](../../../backend/app/src/main/java/com/dataagent/app/security/AccountUserDetailsService.java) | class: AccountUserDetailsService @14 |
| [security/PasswordConfiguration.java](../../../backend/app/src/main/java/com/dataagent/app/security/PasswordConfiguration.java) | class: PasswordConfiguration @10 |
| [security/SecurityConfiguration.java](../../../backend/app/src/main/java/com/dataagent/app/security/SecurityConfiguration.java) | class: SecurityConfiguration @25 |
| [workflow/DbtModelingWorkflow.java](../../../backend/app/src/main/java/com/dataagent/app/workflow/DbtModelingWorkflow.java) | class: DbtModelingWorkflow @39 |
| [workflow/WorkflowChatRuntime.java](../../../backend/app/src/main/java/com/dataagent/app/workflow/WorkflowChatRuntime.java) | class: WorkflowChatRuntime @47 |
