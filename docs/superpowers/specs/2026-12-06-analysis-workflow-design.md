# 通用指标分析工作流设计

**已确认的首版范围**　在普通聊天中分析当前账号可访问的已注册指标，支持单期、趋势、对比、分组和下钻。延续方案 B，在现有 runtime 实现 Spring AI Alibaba v2.1.0.1 的 Agent 节点、人工中断和条件边语义。本文描述目标设计；当前实现基线仍是销售分析。

## 使用目标

“本月有多少订单？”只需一个指标和一个时间范围。“过去八周的订单量走势如何？”还需要周粒度。“上周净销售额为什么下降？”需要明确比较基准，才能判断是否下降。“按渠道看转化率”由指标提供方按渠道口径计算。销售额是这套流程的一种输入。

普通聊天仍可直接回答概念问题。涉及查询时，聊天 Agent 先用 `ask_user` 征得同意。首版的查询边界是注册指标、已声明的时间粒度、可达维度和授权筛选值。任意表临时 SQL、创建或修改指标均在本次分析流程范围之外。

## 选过的方案

| 方案 | 取舍 |
| --- | --- |
| A．引入 Alibaba Graph Core，保留聊天 Agent | 可直接使用图与检查点能力，需要适配两套状态及消息生命周期。 |
| **B．在现有 runtime 实现图与工作流，用户已选** | 自己掌握子 Agent 暂停、恢复及会话存储的关系，负责实现并验证执行语义。 |
| C．同时引入 Alibaba Agent Framework 与 Graph Core | 可直接使用上游 Agent 子图，需维护现有聊天 Agent 与分析 Agent 的两套集成。 |

Spring AI Alibaba v2.1.0.1 提供两条路径。Graph 的 interruptBefore 适合事先知道位置的固定检查点；Agent Framework 的 HumanInTheLoopHook 支持模型在当前步骤主动调用 ask_user 并接收人工回答。本流程选用后者处理口径、周期和下钻问题。[官方人工介入文档](https://www.java2ai.com/docs/frameworks/agent-framework/advanced/human-in-the-loop/) · [官方提问示例](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/examples/documentation/src/main/java/com/alibaba/cloud/ai/examples/documentation/framework/advanced/HumanInTheLoopExample.java#L129)

## 启动确认和图内问答使用同一个 ask_user

普通聊天 Agent 和图内 Agent 都注册同一提问工具，并使用同一套中断、持久化和反馈结算逻辑。Alibaba 的示例通过 `HumanInTheLoopHook.approvalOn("ask_user", …)` 显式允许 `RESPONDED`；工作流示例用 `asNode()` 装配 Agent，并把确定性节点和条件边放在父图。这两处是本设计参照的框架机制。指标目录、启动动作和业务路由由工程定义。[官方人工提问示例](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/examples/documentation/src/main/java/com/alibaba/cloud/ai/examples/documentation/framework/advanced/HumanInTheLoopExample.java#L129-L161) · [官方工作流装配示例](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/examples/documentation/src/main/java/com/alibaba/cloud/ai/examples/documentation/framework/advanced/WorkflowExample.java#L416-L436)

| 等待点的归属 | 如何处理下一条消息 |
| --- | --- |
| 普通聊天，无待答调用 | LLM 识别分析意图。聊天 Agent 调用 `ask_user`，询问是否分析，并保存原始问题、提问时间和建议的分析范围。此时还没有 `analysisId`，指标数据查询次数为零。 |
| 聊天 Agent 等待启动确认 | 用原调用的 `RESPONDED` 工具结果恢复聊天 Agent。“可以，按净销售额”触发结构化启动动作 `start_metric_analysis`，携带原问题和已确认字段进入图。“先不用”结束邀请并回到普通聊天。“你会查哪些数据？”先回答，再发起新的 `ask_user`。 |
| 分析图内的子 Agent 等待回答 | 用原调用的工具结果恢复原节点。用户反问时解释口径并按需再次提问；条件齐全后提交查询意图；明确退出时提交 `EXIT`。 |
| 分析终态 | 保存退出确认或总结，解除活动等待点。普通消息回到聊天 Agent，带旧标识的请求返回 HTTP 409。 |

启动确认和任一图内问题都使用现有聊天载荷 `message + feedback{interruptionId, toolCallId}`。所有者由服务端最近成功提交的快照决定。启动动作只在**已结算邀请且当前回复明确同意后**有效，不能和发起邀请的工具调用在同一批执行。一条同意回复至多创建一个分析实例。新流程中原 `offer_sales_analysis → consent` 专用收答路径由此替代。

## 父图及条件边

进入分析时把原问题、已确认口径和具体时间范围作为父图输入。父图按 `addNode`、`addEdge`、`addConditionalEdges` 声明节点与边，再编译运行。

| 节点 | 完成条件与去向 |
| --- | --- |
| `analyze`，Agent 节点 | 将业务请求解析为注册指标查询。缺少必要字段则在本节点调用 `ask_user`。条件齐全返回 `QUERY` 进入 `query`；明确退出返回 `EXIT → END`。 |
| `query`，只读节点 | 在当前账号下校验并执行结构化查询，保存请求、结果及来源。单期或趋势等已满足请求时走 `summarize`；需要用户选择进一步探索且有可达维度时走 `drilldown`。不可用或空结果交给总结说明实际情况。 |
| `drilldown`，Agent 节点 | 展示已有发现与可选方向，也可回答口径追问。用户选择后返回 `QUERY → query`，仅查询选定范围。用户要求用已有证据总结时返回 `SUMMARIZE → summarize`，要求退出时返回 `EXIT → END`。 |
| `summarize`，总结节点 | 根据已保存的证据给出结论、口径、实际时间范围和数据来源，沿固定边到 `END`，实例状态为 `COMPLETED`。`EXIT` 路径的实例状态为 `CANCELLED`，公开输出为一次退出确认。 |

子 Agent 发起问题时，父游标停在当前节点。父图只在节点完成后计算出边。结束本轮 SSE、暂停子节点和结束整个分析实例是三个不同的状态变化。趋势或单期请求无需经过下钻提问；分组差额说明变化集中在哪里，业务原因仍需对应证据。

以“上周销售额为什么下降”为例，聊天 Agent 的第一次 `ask_user` 询问是否启动分析。用户说“可以，按净销售额”，这次调用就已结算。进入 `analyze` 后，子 Agent 用第二次 `ask_user` 询问对比周期。用户反问“净销售额怎么算的？”，回复先结算第二次调用；子 Agent 按指标定义解释，然后在同一节点用第三次 `ask_user` 再问对比周期。此时重启，应恢复第三个问题；前两个问题的回复都已过期。

用户答“和前一周比，先按渠道看”，子 Agent 返回 `QUERY`。若两期结果显示降幅集中在线上渠道，且目录支持进一步按地区查看，`drilldown` 用 `ask_user` 展示这一发现并询问是否继续。回复“只看华东地区”时，子 Agent 按已确认的渠道和地区范围提交查询；回复“不再下钻，直接总结”时走 `drilldown → summarize → END`；回复“退出分析，回到聊天”时走 `drilldown → END`。三种选择都先结算当前提问，再由父图执行相应条件边。

## 注册指标与只读查询契约

沿用按账号获取指标定义、按账号查询的接口边界，将现有 `SalesEvidenceSource` 的“两期可加总分组金额”推广为指标目录和结构化结果。目录给出稳定指标 ID、业务定义、单位、聚合语义、业务时间、支持的粒度和可达维度。重名或口径有歧义时展示目录中的候选供用户选择。数据提供方适配现有指标服务；本次设计不指定新的存储或具体供应商。

| 场景 | 必要输入 | 结果及示例 |
| --- | --- | --- |
| 单期 | 指标、一个时间范围 | 一个区间值及单位，例如本月订单量。 |
| 趋势 | 指标、时间范围、时间粒度 | 按时间排序的桶及每桶指标值，例如过去八周的周订单量。缺失桶按指标口径标明。 |
| 对比 | 指标、目标期、对比期 | 同口径的两期值，按单位展示差额、变化率或百分点变化。基期为零时说明变化率不可计算。 |
| 分组 | 在上述请求上指定可达维度 | 每行返回维度原始键、展示名和该组的指标值，例如各渠道转化率。总体值按指标定义独立计算。 |
| 下钻 | 引用已有结果，继承指标、周期、已有筛选，增加用户选定的成员键和下一维度 | 如在“华东”原始键范围内按门店分组；同名门店仍以各自原始键区分。使用新筛选执行一次查询，并保留上一级证据。 |

查询仅接收结构化字段。服务端以登录账号重新校验指标、维度、时间粒度、过滤路径及访问权限，模型只负责表达查询意图。金额和订单量仅在目录声明可加总时才可按组解释贡献。转化率等比率指标由数据提供方从分子、分母按请求粒度计算；两个渠道 1/2 与 9/10 的总体转化率应为 10/12。累计值、快照值依各自指标口径处理。实际零值、缺数和零分母分别表达。

每次查询保存指标 ID 及当时采用的定义、单位、粒度、明确起止日、分组键与筛选、结果和来源。相对日期锚定首次表达它的那条消息；默认上海时区、周一开周，已注册的指标日历优先。目录找不到指标时在原节点说明或询问候选；无授权、无数据源或缺数时如实说明。总结只能引用本次已取得的证据。

## 检查点和反馈恢复

### 本地源码核对

参考仓库为 `E:\IdeaProjects\agent-root\spring-ai-alibaba`。核对时本地 HEAD 为 `5ee65c44a`，比项目指定的 `v2.1.0.1` 多 8 个提交。以下行为均按标签提交 `ca819dc541f1f84112180d98148ed2efa0fbe986` 核对。

| 运行阶段 | 上游源码与本项目采用的语义 |
| --- | --- |
| 进入业务节点 | `ReactAgent.asNode()` 把编译后的 Agent 图包装成父图节点。适配器首次进入时传入父状态，是否继承聊天消息由 `includeContents` 控制；恢复时使用子图运行配置，避免把父图历史重新追加一遍。[ReactAgent 适配器](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/spring-ai-alibaba-agent-framework/src/main/java/com/alibaba/cloud/ai/graph/agent/ReactAgent.java#L1035) |
| 暂停并交付问题 | `HumanInTheLoopHook.interrupt` 生成或读取待处理的中断。一个工具批次中有待答调用时，该批次一起暂停。`NodeExecutor` 先保存新中断，再返回中断事件。子图上报的检查点引用含子 threadId 和 checkpointId；父图保存子图暂停标记和可用的子检查点引用，以便回到该业务节点。[NodeExecutor](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/spring-ai-alibaba-graph-core/src/main/java/com/alibaba/cloud/ai/graph/executor/NodeExecutor.java#L142) · [GraphRunnerContext](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/spring-ai-alibaba-graph-core/src/main/java/com/alibaba/cloud/ai/graph/GraphRunnerContext.java#L486) |
| 接收人工回复 | 上游 Studio 从请求构造 `InterruptionMetadata`，将其通过 `addHumanFeedback` 放入同一 thread 的运行配置，以空的新输入恢复。项目应让界面回传它实际展示的问题对应的 interruptionId 和调用标识，服务端再按当前登录账号和会话核对。这样，旧页面上的回答无法误填刚产生的新问题。[Studio 恢复入口](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/spring-ai-alibaba-studio/src/main/java/com/alibaba/cloud/ai/agent/studio/controller/ExecutionController.java#L237) |
| 结算并继续 | Hook 校验中断、调用标识、工具名及允许的决定类型。对 `RESPONDED`，将非空回答写成与原始模型调用配对的 `ToolResultPart`，本次 `ask_user` 回调跳过。若只有 `withResume()` 而无实际反馈，仍返回待答问题。后续模型若继续提问，产生新的中断。[反馈校验与结算](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/spring-ai-alibaba-agent-framework/src/main/java/com/alibaba/cloud/ai/graph/agent/hook/hip/HumanInTheLoopHook.java#L173) |

上游回归测试还覆盖两个容易遗漏的行为：重新构建 Agent 后仍使用检查点中原有的提问策略；新一轮中断产生后，即使模型复用工具调用标识，上一轮的 interruptionId 也无法结算本轮。项目验收应覆盖这两种情况，并核对答复作为工具结果只消费一次。[上游恢复与过期反馈测试](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/spring-ai-alibaba-agent-framework/src/test/java/com/alibaba/cloud/ai/graph/agent/AgentToolCallingAdvisorBoundaryTest.java#L535)

**本项目的适配。** 复用现有会话快照。在等待点记录所有者（聊天 Agent 或图内子 Agent）、其 thread 和 checkpoint 版本、原始助手工具批次、调用在批内的位置、当时允许的反馈类型及公开问题。启动确认由聊天检查点持有；分析开始后，父图另外保存 `analysisId`、业务游标、已确认字段、证据、`childRef` 和完整子快照。一个账号的同一会话同时只有一个可答问题。

1. 发问时先暂停整个工具批次，将公开问题、待答标识、可恢复位置和本轮 run 终态在同一事务发布，再发送 SSE。刷新历史只返回已提交的问题。
2. 回复时在账号和会话锁内读取最近成功快照，匹配当前中断和原工具调用。图内另核对父引用、子节点和子检查点版本。使用原助手批次与相同调用 ID 生成一条非错误工具结果，然后恢复原所有者。公开聊天显示用户发言，模型续跑只接收一次配对的工具结果。
3. 再次提问生成新的中断标识；即使模型复用工具调用 ID，旧反馈也会冲突。启动、退出和总结完成后，原问题失效。事务回滚仍保留最近成功的等待点；事务已提交但 SSE 丢失时，前端先读历史再开放操作。
4. 升级时按已保存流程类型和版本恢复。旧销售邀请及在途销售子检查点继续使用其原工具名、原批次和恢复规则直至收尾；新会话走通用入口。历史与旧标签页遵循同样的归属和过期校验。

## 验收

| 场景 | 可观察结果 |
| --- | --- |
| 启动前反问、拒绝、同意 | 反问结算原调用并可再问；拒绝不创建实例。同意并补充指标时只启动一次，首次进入图已带上该口径。不同聊天会话的反馈不能串用。 |
| 五类查询 | 用同一注册指标目录跑单期订单量、八周趋势、两期净销售额、按渠道转化率、地区下钻到门店。检查实际查询参数、结果粒度、单位和来源。单期不索要对比期；比率总体是 10/12；同名成员各自出行。 |
| 多轮问答与日期 | 对比期未给时依次追问“净销售额怎么算？”和“退款算哪天？”。每次恢复同一节点，旧调用只有一条工具结果，数值查询次数为零。周日说“上周”、周一确认，实际范围仍按周日计算。 |
| 查数、退出与总结 | 获得已注册指标、范围和必要维度后才查数。下钻只增加所选范围的查询。`SUMMARIZE` 复用证据生成一次总结；`EXIT` 直接结束，两条分支均不额外查数。 |
| 权限与数据边界 | 未注册指标、不可达维度、越权成员和临时 SQL 请求均不能触发越界查询；无数据、真实零值、零分母给出可区分的结果。 |
| 冷启动与竞争 | 使用 PostgreSQL，分别在启动确认和图内提问处重启应用，验证恢复到原所有者和同一次 `ask_user`。两标签页同时回复最多一个成功；终态提交后再重启，重放旧反馈返回 409，模型、查询和总结均不再执行。 |
| 兼容性 | 以旧版销售邀请和带原工具名的待答子快照为夹具，验证升级后可分别拒绝、继续、退出；新会话按新版启动。 |

本次交付为设计修订。已确认范围为注册指标与上述五类分析；生产指标目录和查询服务的具体绑定在实施阶段确定。
