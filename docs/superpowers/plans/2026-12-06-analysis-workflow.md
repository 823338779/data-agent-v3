# 数据分析 Workflow 与 ask_user 恢复实现计划

> 已实施。下文保留原任务拆分。实际的工具批次与恢复校验在 `ChildAgent`；公开反馈标识在 model 模块；原计划中的恢复单测分别落在 `AskUserInterruptionTest`、`ParentChildCheckpointIT` 和 `AnalysisWorkflowChatIT`。

**验收记录（2026-12-06）**　后端全量回归 148 项通过；随后新增的两项独立 JVM 重启测试也通过。PostgreSQL 16 和文件 H2 各使用三个进程，依次保存待答问题、恢复并提交终态、重放旧反馈。退出与总结两组旧标识在最后一个进程均返回 HTTP 409，检查点和历史保持一致。前端 17 项测试及生产构建通过。外部模型和销售数据源使用测试替身。

**目标**　在已有聊天中运行销售分析。子 Agent 可在同一业务节点内多次提问，重启后能结算原来的提问，再继续执行。

**架构**　沿用方案 B。父图编排分析降幅、下钻和总结。所有待答回复都经 `RESPONDED` 回到原 `ask_user`。当前子 Agent 完成节点后返回业务决定，父图读取 `decision` 选择条件边。

**技术栈**　Java 17、Spring Boot 4.2.0、Spring AI 2.1.0、Reactor SSE、MyBatis、PostgreSQL、文件 H2、React。沿用项目现有依赖。

**依据**　[工作流设计](../specs/2026-12-06-analysis-workflow-design.md)。本地参考库为 `E:\IdeaProjects\agent-root\spring-ai-alibaba`，以 `v2.1.0.1` 标签（`ca819dc54`）为准。父子恢复参考 [GraphRunnerContext](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/spring-ai-alibaba-graph-core/src/main/java/com/alibaba/cloud/ai/graph/GraphRunnerContext.java#L486)，反馈结算参考 [HumanInTheLoopHook](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/spring-ai-alibaba-agent-framework/src/main/java/com/alibaba/cloud/ai/graph/agent/hook/hip/HumanInTheLoopHook.java#L133)，验收语义参考 [工具调用恢复测试](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/spring-ai-alibaba-agent-framework/src/test/java/com/alibaba/cloud/ai/graph/agent/AgentToolCallingAdvisorBoundaryTest.java#L535)。

## 全局约束与起点

- 一条用户消息登记一个聊天 run。等待用户时结束本轮 SSE，释放活动 run；分析实例、业务节点和未完成工具调用可跨 run 存在。
- 普通聊天、启动邀请、已启动分析有独立入口语义。明确同意才开始分析；口径和两期日期齐全才可查数。生产销售数据源和授权另行确定，固定数据只用于验收。
- 工作区已有未完成的上一版草稿。其 `StateGraph`、只读查询和数据库夹具可复用。实施时逐项替换 `clarify`、`sales_analysis_feedback` 和先写普通状态再重新调用模型的路径。已有草稿测试须改为验证本计划的调用顺序。先记录当前分支及构建基线，区分草稿与其他工作。
- 首版一次只展示一个待答问题。不同缺项可在同一问题中询问。读写继续限定在当前账号和会话，保存器对 PostgreSQL 和文件 H2 提供相同行为。

## 审查重点

| 容易出错的情形 | 必须观察到的结果 | 任务 |
| --- | --- | --- |
| 父图可见，但引用的子快照未提交 | 历史、问题、父游标和匹配的子状态同时可见或同时回滚 | 2、6 |
| 模型在两轮复用相同 tool call ID；旧标签页迟到 | 旧 interruptionId 被拒绝，当前问题保持待答 | 3、5、6 |
| 用户回复是反问，或同一批中还有只读查询 | 回答只注入原调用一次；暂停期间整批暂缓，条件不全不得查数 | 1、3、4 |
| 更新策略或重启服务后只能重新发问 | 原问题、决策策略、子游标和调用参数能直接还原 | 1、2、6 |
| 同一待答问题同时收到退出和总结，或终态提交后客户端断线 | 只有一个回复成功推进；重启后旧标识得到 409，两条终态路径都不会再次执行 | 3、4、5、6 |

## 一份可恢复的父子检查点

**项目存储决定。** 首版是串行父图，同一时刻只有一个活动子 Agent。沿用 `chat_checkpoint.state_data`：在同一条父快照的 workflow 区段中保存父游标、`childRef` 和一个带身份的完整子快照。一行写入即可保证引用与内容原子发布。上游支持不同 saver；首版采用同库存储，保留其按子 thread 和精确 checkpoint 恢复的语义。

| 位置 | 持久化字段及语义 |
| --- | --- |
| 外层会话快照 | 数据库按 userId、sessionId、runId 归属；最新成功发布的会话检查点是下一条请求的入口。 |
| 父图 | analysisId／父 threadId、流程名、父业务状态（已确认口径定义、日期、证据）、被暂停的业务节点及 childRef。例：父节点仍在 analyze，childRef 为 (childThread=A, checkpoint=C1)。 |
| 子快照 | 自身的 childThreadId、childCheckpointId、Agent 名、子执行位置“结算待审工具批次”、模型轮次、带角色的模型消息、原始助手工具调用批次及顺序、批次处理进度、节点局部状态。子 thread 在当前节点的这次执行中稳定；每次发布的新子快照有独立版本。 |
| 待答中断 | interruptionId、原调用在本批的位置及原始 toolCallId、工具名、原参数、已显示问题和选项、当时允许的决策 RESPONDED。重启后沿用保存的策略。新问题产生新的 interruptionId，即使模型复用 toolCallId 也能区分。 |

子消息复用现有 `SessionEventCodec` 的编码规则，保留 `AssistantMessage` 的工具调用和配对的工具结果。现有 `ChatCheckpointService` 专门编解码顶层 messages，实施时须显式编解码嵌套的子 messages，防止重启后读成普通 Map。凭据、模型客户端、线程及 SSE 连接按请求重建。普通会话没有活动 workflow 时沿用已有读取逻辑。

## 从提问到恢复原调用

1. **子 Agent 产生调用。** 模型在 analyze 中发出 `ask_user`，例如调用 K7，问题为“净销售额和哪个周期比？”。运行时在执行这批工具前识别中断 I1。保留这条完整助手消息；`ask_user` 回调执行次数为零。
2. **父图发布等待点。** 子 Agent 返回中断和 C1。父图保持在 analyze，将 (A, C1) 和 C1 内容写入父快照 P1。由现有 `finishCompleted` 的同一事务保存公开问题、父子状态和聊天 run 终态。事务提交后才发送带待答标识的 SSE 完成事件。对工具参数的流式片段做内部聚合，界面只在提交后得到可回复的问题。
3. **聊天入口绑定回复。** 当前界面发送用户原文及它实际展示的 (I1, K7)。服务端在登记 run 的短事务内，按登录账号和会话加锁、读取最新成功快照、校验待答标识及非空回复。父引用必须精确匹配子快照的 (A, C1)。过期、重复或缺少必要标识返回冲突，保持原问题，且不登记一条伪成功的回复。
4. **结算原批次。** 使用恢复配置把 `ToolFeedback(I1, K7, ask_user, RESPONDED, 用户原文)` 传入子执行器，首次父输入和原用户提问均不重放。检查工具名、调用位置和已保存策略。把回复构造成原 K7 的非错误 `ToolResultPart`；合法的同批其他工具按策略执行，回执按原批次顺序交给模型。聊天历史可显示一条用户发言，子模型上下文里该回复只占对应工具结果一次。
5. **业务节点决定下一步。** 回复“净销售额怎么算？”时，子 Agent 依据定义解释，并发起另一条 `ask_user`。父图仍在 analyze，发布 (A, C2) 和 I2；金额查询计数为零。回复“和前一周比”后才允许查数。子节点完成时交回结构化业务更新，父图清除已结算的等待引用，沿条件边前进。后续下钻问题使用其自己的子执行和中断。

**失败与重试。** 同会话已有活动 run 时沿用互斥约束。一次成功提交只能结算当前等待点一次。若模型执行、取消或最终事务失败，失败 run 的公开记录按现有规则保留，恢复入口仍指向最近成功发布的等待点；重试允许重复未提交的只读计算。若仅在提交后断线，客户端先重新读取历史及当前待答标识，避免自动重投旧回复。只读取等待状态时返回保存的问题，不生成工具结果、不调用模型。

## 恢复原 ask_user 后，由父图决定退出或总结

例：父图停在 `drilldown`，子检查点 C1 保存了中断 I1 和提问 K7。点击选项和输入文字都提交同一份反馈标识 (I1,K7) 及用户原文。聊天入口执行任务 3 的恢复校验。子 Agent 从 C1 收到与 K7 配对的工具结果，解释用户意图。此时才可能产生业务字段 `decision`。`RESPONDED` 是工具反馈类型，`EXIT` 和 `SUMMARIZE` 是本项目定义的节点输出。

| 用户的回复 | 当前子 Agent 的输出 | 父图行为和公开结果 |
| --- | --- | --- |
| “退出分析，回到普通聊天” | 在 `analyze` 或 `drilldown` 返回 `decision=EXIT`，完成当前节点 | 条件边从当前节点直接到 `END`。分析状态为 `CANCELLED`，显示一次“已退出本次分析” |
| 在下钻处说“不再下钻，直接总结” | `drilldown` 返回 `decision=SUMMARIZE`，完成当前节点 | 条件边进入 `summarize`，使用已有证据生成一次总结，再沿固定边到 `END`。分析状态为 `COMPLETED` |
| 在下钻处说“算了”，意图仍不清楚 | 原 K7 已结算。子 Agent 调用新的 `ask_user` 询问“用已有数据总结，还是退出分析？” | 父图留在原节点，发布新子快照及新中断标识；旧 I1/K7 立即过期 |

父图用 `addConditionalEdges` 注册两个交互节点的出边，路由函数只读本次完成节点返回的决定。子 Agent 再次提问时直接发布等待点，出边求值次数为零。销售节点先问清意图，再在后续工具批次发起依赖答案的查询；退出或直接总结均不新增销售查询。Alibaba 在暂停期间保护原检查点目的地，以上路由发生在节点完成之后。[检查点更新约束](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/spring-ai-alibaba-graph-core/src/main/java/com/alibaba/cloud/ai/graph/CompiledGraph.java#L448-L461) · [父图条件边示例](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/examples/documentation/src/main/java/com/alibaba/cloud/ai/examples/documentation/framework/advanced/HumanInTheLoopExample.java#L535-L546)

**提交终态与失效规则。** 父图抵达 `END` 后，沿用 `finishCompleted` 在同一事务保存公开答复、分析实例标识及终态、父图最终位置和聊天 run 的成功状态。两条终态均清空活动子引用和 `pendingQuestion`。已提交的历史等待快照可以保留。读取和恢复始终以当前账号、会话最新成功快照为准：缺少匹配的活动中断时，携带旧反馈的请求返回 HTTP 409。用户下一条普通消息进入聊天 Agent。终态提交回滚时仍以最近成功的等待点为准；提交成功后即使丢失 SSE，旧反馈也不可再消费。

## 实施任务

下列路径使用现有模块前缀。R、M、P、A、T 分别代表 `backend/runtime/src/main/java`、`backend/model/src/main/java`、`backend/persistence/src/main/java`、`backend/app/src/main/java`、`backend/app/src/test/java`，均再接 `com/metricplatform/runtimeimpl/`。F 代表 `frontend/src/`。每个任务先运行新增断言观察失败，再实现、复跑、单独提交。

### 1．让子 Agent 在工具调用处暂停

**文件**　R 下的 `agent/ReactAgent.java`、`tool/executor/AgentToolCallingManager.java`、`workflow/ChatWorkflow.java`；新增 `workflow/PendingQuestion.java` 与 T 下的 `workflow/AskUserInterruptionTest.java`。

- [ ] 编写 `pausesWholeBatchBeforeAnyCallback`：脚本模型同批发出一个只读调用和一个 ask_user。断言返回中断、保存两次调用的顺序、两种回调计数均为 0。另测一批出现两个 ask_user 时，在执行前要求重新生成单个合并问题，受现有模型轮次上限约束。
- [ ] 运行 `Test-AgentCases 'AskUserInterruptionTest'`，确认红灯后，将中断检测放在完整批次聚合、协议校验之后和任何工具执行之前。子 Agent 返回“已完成”或“已中断”的执行结果，父图接收结果；子节点共用已开始的聊天 run。
- [ ] 实现从保存的待审批批次生成 PendingQuestion，以及按原批次顺序结算的入口。测试验证 RESPONDED 时 ask_user 回调仍为 0，已获准的同批只读调用仅在恢复后执行。复跑本测试及 `ToolInterceptionCancellationTest`，提交子 Agent 中断契约。

### 2．持久化可精确寻址的父子快照

**文件**　R 下的 `workflow/StateGraph.java`、`persistence/Saver.java`；新增 `workflow/ChildCheckpoint.java`；P 下的 `persistence/PostgresSaver.java`、`persistence/service/ChatCheckpointService.java`；T 下新增 `persistence/ParentChildCheckpointIT.java`。

- [ ] 写 `publishesParentAndExactChildTogether`：保存父节点 analyze、(A,C1)、I1/K7 及含工具调用的子消息，用新 Spring 上下文从同一库读取；断言引用、自身 ID、子游标、消息类型、工具参数和已确认字段全部相符。
- [ ] 运行 `Test-AgentCases 'ParentChildCheckpointIT'`。实现父图接收子中断及序列化映射；在同一事务完成公开问题、完整父快照、run 终态的提交。恢复时使用父快照内的 childRef 取匹配版本。父子版本不符则报告状态不一致，禁止从入口猜测性重跑。
- [ ] 写入失败注入：在写父快照或更新 run 终态时抛错。确认数据库中没有可见的新问题或孤立引用，历史仍返回上次成功位置。复跑 `Test-AgentCases 'ParentChildCheckpointIT,PostgresSaverIT,H2BootstrapIT'`，提交持久化变更。

### 3．将人工回复交给同一次 ask_user

**文件**　M 下的 `api/ChatRequest.java`；A 下的 `api/ChatService.java`、`api/ChatExceptionHandler.java`；R 下的 `workflow/ChatWorkflow.java`、`agent/ReactAgent.java`；P 下的 `persistence/PostgresSaver.java`；T 下新增 `workflow/AskUserResumeTest.java`。

- [ ] 添加可选请求字段 `feedback: {interruptionId, toolCallId}`，回复文字复用已有 message；保留普通聊天请求形状。实现时用 `resume(parentSnapshot, feedback, message)` 表示语义：校验当前中断 → 恢复精确子快照 → 注入一次工具结果 → 从原批次继续执行。服务端从已存请求确定工具名和 RESPONDED 策略。
- [ ] 先写 `responseBecomesExactlyOneResultOfOriginalCall` 和 `rejectsPreviousInterruptionWhenModelReusesCallId`。前者检查恢复后第一条模型请求含原助手调用和一个对应 ToolResponseMessage，回复文本作为新 UserMessage 的计数为 0；后者令 I1、I2 共用 K7，旧 I1/K7 得到 HTTP 409。
- [ ] 跑红后实现绑定检查与恢复，把检查纳入原有账号、会话、活动 run 锁边界。只读刷新、两个并发回复、跨账号回复、成功后重发、无等待点却携带反馈分别测试。复跑 `Test-AgentCases 'AskUserResumeTest,MultiAccountIsolationIT'`，提交反馈入口。

**跨 run 的配对断言。** 让提问和回复各自完成一个聊天 run。检查恢复后第一条模型请求：原助手批次只出现一次，K7 只有一个结果。调用与结果由子消息记录跨 run 配对。公开聊天历史分别展示原问题和本轮回复；现有 `Saver.appendToolResult` 的 `assistantSequence` 属于本 run，不能用上一轮的序号写本轮回执。

- [ ] 在 `AskUserResumeTest` 参数化“退出分析”和“不再下钻，直接总结”。捕获恢复后第一次模型请求，断言两者都包含原 K7 及唯一一条携带原文的工具结果。查询 `ask_user` 回调计数为零；聊天入口不解析业务决定。
- [ ] 在 `PostgresSaverIT` 让两个标签页对同一 I1/K7 分别提交退出、总结，用同步屏障交换先后顺序。先受理的回复独占本轮执行，另一请求返回冲突；成功提交后重新投递旧标识仍返回 409。注入终态事务回滚，验证原等待点可重试。复跑 `Test-AgentCases 'AskUserResumeTest,PostgresSaverIT'`。

### 4．将业务决策留在分析和下钻节点

**文件**　A 下的 `analysis/SalesAnalysisWorkflow.java`、`analysis/SalesEvidenceSource.java`、`config/ChatConfiguration.java`；T 下的 `analysis/SalesAnalysisWorkflowTest.java`、`workflow/StateGraphTest.java`。

- [ ] 用普通聊天、拒绝邀请、同意并给全参数、连续反问、同一句话解释并确认写用例。金额夹具为华东 100→70、华南 50→55，应得到总体 150→125。为 `analyze` 和 `drilldown` 各写一例恢复后返回 `EXIT`，另测下钻处返回 `SUMMARIZE` 和再次提问。检查节点输出、实际经过的节点及最终状态。
- [ ] 运行 `Test-AgentCases 'SalesAnalysisWorkflowTest,StateGraphTest'`。把上一版的通用澄清与收回复节点替换为分析降幅、下钻分析、总结。两个 Agent 节点均可调用同一 ask_user；查询入口只接收已确认的指标标识和两段实际日期。保存指标定义和来源；未配置来源时如实说明。
- [ ] 将 `decision` 写入当前节点的完成结果。两个节点的条件边都映射 `EXIT → END`，下钻节点另映射 `SUMMARIZE → summarize`；`summarize → END` 用固定边。断言退出跳过总结，直接总结只复用已有证据，追问仍停原节点。复验周日提问、周一同意及用户改选日期的现有用例，复跑本任务测试并提交业务图。

### 5．把可回复的问题交付到已有聊天框

**文件**　M 下的 `agent/AgentEvent.java`、`persistence/ConversationSnapshot.java`；A 下的 `api/ChatController.java`、`api/ConversationViewMapper.java`；F 下的 `types.ts`、`stream.ts`、`conversation.ts`、`history.ts`、`App.tsx` 和新增 `WorkflowReply.test.tsx`。

- [ ] 写 UI 测试：首次 SSE 和刷新后的 GET 历史均得到同一个 `pendingQuestion: {interruptionId, toolCallId, question, options}`。发送请求携带所见问题标识，普通输入保持原格式。
- [ ] 在有待答问题时展示“退出分析”，下钻提问另提供“不再下钻，直接总结”。按钮与自由输入均发送 `message + feedback`，前端只传用户选择的文字和所见问题标识。扩展 `WorkflowReply.test.tsx` 验证两者携带同一对标识、终态提交后按钮消失、普通输入恢复。无待答调用时沿用现有流式输出和停止本轮输出的行为。
- [ ] 跑红后为已提交的 SSE 终态和历史顶层增加相同的可选 pendingQuestion。历史投影与已发布检查点使用同一一致性读取；只向客户端提供公开提问及关联标识。对话框沿用自由输入，选项可空。冲突时保留草稿、刷新问题，让用户重新决定，避免把旧答案自动绑定到新问题。
- [ ] 在 frontend 运行 `npm test -- WorkflowReply.test.tsx`、`npm run build`。验证关闭后刷新、切换会话和两个标签页，问题、答复和运行终态各显示一次，提交聊天协议与界面变更。

### 6．通过真实聊天入口完成两次重启验收

**文件**　T 下重写 `config/AnalysisWorkflowChatIT.java`，复用 `persistence/PostgresTestDatabase.java` 和 `persistence/H2TestDatabase.java`。执行真实认证上下文下的 HTTP、SSE 和历史读取。外部模型与销售源用带调用记录的测试替身。

| 时点 | 操作 | 必查断言 |
| --- | --- | --- |
| 初始进程 | 同意按净销售额分析，Agent 调用 ask_user 问对比期 | 提交后 SSE、历史均返回 I1/K7；父节点 analyze 指向 (A,C1)；金额查询 0，ask_user 回调 0 |
| **重启一** | 关闭整个应用，保留数据库；重建 Graph、Agent、Saver 和模型替身；先 GET 历史 | 读回同一个 I1/K7、问题、(A,C1) 及保存的允许策略。刷新不调用模型、不产生新问题 |
| 恢复与追问 | 带 I1/K7 回“净销售额怎么算？”；再问退款日期 | 每轮第一条模型输入包含匹配的工具结果。父节点仍为 analyze；再次发问时 interruptionId 和子快照版本更新。故意复用 K7 并发送旧 I1/K7，断言拒绝，金额查询仍为 0 |
| 周期确认 | 带最新标识回“和前一周比” | 首次取得总体与区域证据；出现下钻问题时父节点为 drilldown，指向该节点的子检查点，保存新的问题标识 |
| **重启二** | 再次重建应用，从历史取回下钻问题。两组独立会话分别回答“不用下钻”和“按华东门店查” | 前者直接总结且总额/分组查询计数不增；后者只增加华东门店查询。摘要中包含两期日期、口径和数据来源，结束后清空 pendingQuestion |

- [ ] 分别以 PostgreSQL Testcontainers、文件 H2 跑完上表。把所有工作状态留在数据库；新模型替身按实际收到的历史判定如何应答。只允许测试进程保留观测计数和期望值。重启时改变新 Agent 默认审核策略，验证待答调用仍用原中断策略。
- [ ] **终态前后的冷启动验收。** 在 `AnalysisWorkflowChatIT` 编写参数化用例 `completedDecisionRejectsOldFeedbackAfterRestart`。在 PostgreSQL 和文件 H2 上各跑三组：分析节点退出、下钻节点退出、下钻节点直接总结。
  1. **保存等待点后重启。** 记录实例、父节点、子检查点及原 I1/K7。关闭应用，仅保留数据库。重建应用后从历史取回原问题和标识；首次刷新不调用模型。
  2. **恢复并核对路由。** 经真实聊天入口提交退出或总结。记录恢复的子检查点确为原版本；首个子模型请求包含原 K7 和唯一一条配对的 `RESPONDED` 工具结果，回复未作为新的 UserMessage 注入。验证执行顺序为子节点完成、父图计算出边、抵达终态。退出组总结次数为 0，直接总结组为 1 且引用已有证据。三组新增销售查询均为 0。
  3. **终态提交后再次重启。** 丢弃最终 SSE，关闭应用，仅保留数据库。新进程 GET 历史可见一次退出确认或一次总结；最新快照的父位置为 `END`，实例状态分别为 `CANCELLED` 或 `COMPLETED`，无活动子引用及待答问题。
  4. **重放旧回复。** 从旧标签页再次 POST 原 I1/K7，断言 HTTP 409、最新快照 ID 与公开历史不变。重启后的子 Agent 恢复、模型调用、工具结果写入、查询和总结次数均为零。普通消息进入普通聊天。再经用户确认开启新分析，即使测试模型复用 K7，旧 I1/K7 也不能回答新问题。
- [ ] 在子中断发布前、回复已受理但新状态提交前各注入一次失败。再模拟提交后丢失 SSE 末尾事件。分别核对数据库游标、历史问题、模型消息中的调用/结果配对，以及重试后的查询计数。
- [ ] 运行 `Test-AgentCases 'AnalysisWorkflowChatIT,ParentChildCheckpointIT,AskUserInterruptionTest,AskUserResumeTest'`，然后 `Test-AgentCases '*Test,*IT'`。在 frontend 运行 `npm test` 与 `npm run build`。确认两种数据库的用例均被执行，保存两次重启前后父子标识、调用配对和查询次数，提交端到端验收。

## 后续实施时的测试命令

在仓库根目录的 PowerShell 中定义下列函数。每个定向命令以 app 模块 Surefire 报告实际执行指定用例、失败数为零且 Maven 输出 BUILD SUCCESS 为通过标准。PostgreSQL 集成测试需要 Docker。

```powershell
function Test-AgentCases([string]$Cases) {
    .\mvnw.cmd -pl backend/app -am test "-Dtest=$Cases" '-Dsurefire.failIfNoSpecifiedTests=false'
}
```
