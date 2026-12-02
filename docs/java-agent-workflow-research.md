# Java Agent 工作流选型调研

调研日期为 2026 年 12 月 2 日。本文面向 Data Agent 的交互式问答，也给出新建 Java 应用和跨进程长任务的选型条件。结论来自当前工作区源码和官方文档，未对候选框架做集成实测或性能对比。

## 当前项目适合从哪里开始

建议沿用单 Agent 工具循环。开放式探索允许模型逐步选工具，顺序已知且要求可复核的业务片段用普通 Java 方法组织。首个验证场景可以选“解释指定指标的口径与可用维度”。它已有真实工具，结果可以和平台定义逐项比对，也能测出固定部分交给 Java 后是否减少模型往返。Anthropic 对固定流程、动态工具选择及二者组合的讨论提供了这一区分的依据。[工作流与 Agent 模式](https://www.anthropic.com/research/building-effective-agents)

工程使用 Java 21 和 Spring Boot 4.1.0。`AgentRunner` 每次请求前接收本轮补充并组装上下文，收到完整模型回复后记录工具调用，通过 `ToolExecution` 执行并保存回执，再决定续答或结束。一次 Run 最多发起 30 次业务模型请求。若再套一层框架自动工具循环，须解决谁能在两次模型调用之间接收补充、谁记账、谁发送 SSE 工具事件。优先保留这些已有行为。[产品 POM](../pom.xml) · [AgentRunner](../backend/agent-runtime/src/main/java/com/datagent/agent/AgentRunner.java) · [运行与持久化说明](../README.md)

## 用一个真实问题划分职责

以用户提问“成交额怎么算，可以按哪些维度拆？”为例。以下是建议试验的编排方式，底层工具已有实现。[平台资产工具及入参定义](../backend/tool/src/main/java/com/datagent/tool/asset/PlatformAssetTool.java)

| 步骤 | 谁负责 | 输入、输出与结束条件 |
| --- | --- | --- |
| 找到指标 | 模型理解用户说的业务词，工具检索 | 用 `search_metrics` 搜“成交额”。遇到支付成交额、下单成交额等合理候选时，结合用户已提供的范围消歧；信息仍不足就列候选请用户选择。 |
| 取回证据 | Java 与指标平台 | 明确指标后按 `resourceId` 调 `get_metric_definition`，再按已核实的 `queryName` 调 `list_metric_dimensions`。环境来自会话，同一轮读取固定构建。版本变化时结束该次读取并重新核实。 |
| 组织回答 | 模型 | 依据回执解释公式、单位和可用维度。工具缺少单位，就明确告知单位未提供。遇到“上月成交额是多少”这一类请求，需要另接平台取数能力。 |

实现上，先用现有工具循环跑出基线。若轨迹显示模型常常找到正确指标，却漏查维度或用错标识，可在现有工具层为这个双项问题提供组合读取，内部复用原有带会话作用域的执行逻辑。仅问口径时继续单独读取定义。语义查询、授权和指标定义仍由 Metric Platform 提供。模型和工具的出入参协议、工具分派、结果回传分别已有归属模块。[Java 模块与依赖方向](../README.md)

## 框架按需求选择

| 需求 | 优先考察 | 取舍 |
| --- | --- | --- |
| 新建 Spring 服务，核心是模型调用、工具和流式回复 | Spring AI | 提供 `ChatClient`、工具声明和应用自行控制执行循环的接口。普通 Java service 就能组织固定步骤。已有运行时可只评估模型适配层，更换适配前要验证本地 Responses 端点的流式工具行为。[Spring AI 工具调用](https://docs.spring.io/spring-ai/reference/api/tools.html) |
| 多条流程反复出现条件路由、回退、并行汇合或节点级暂停 | Spring AI Alibaba Graph | 可用 `StateGraph` 显式定义状态、节点和边，普通 Java 逻辑和 Agent 都能成为节点。跨进程恢复要配置持久化检查点。官方 2.0.x 示例将 2.0.3.0 与 Boot 4.1.3 对齐，接入本项目的 4.1.0 需验证依赖组合。[工作流](https://www.java2ai.com/docs/2.0.x/frameworks/agent-framework/advanced/workflow/) · [检查点](https://www.java2ai.com/docs/frameworks/graph-core/core/persistence/) · [版本矩阵](https://www.java2ai.com/docs/2.0.x/versions/) |
| 想用 Java 接口快速比较串行、并行和多 Agent 组合 | LangChain4j Agentic | 支持声明式 Agent 和共享执行状态。官方将整个 `langchain4j-agentic` 模块标为实验性，适合先做可替换的原型。[Agentic 官方教程](https://docs.langchain4j.dev/tutorials/agents/) |
| 发布、部署或审批会跨服务和进程重启，必须接着跑 | Temporal Java SDK | Workflow 保存流程进度并按历史重放；模型请求、Git 与 HTTP 调用放入 Activity。外部写入仍须用业务幂等键或远端结果核对处理重试。代价是运行 Temporal Service 或使用 Cloud，并维护 Worker。[Java SDK](https://docs.temporal.io/develop/java) · [Activity 执行约束](https://docs.temporal.io/activity-definition) |
| 产品要求业务人员在流程图里维护审批人、期限和人工任务 | BPMN 引擎，如 Camunda | 适合用 BPMN 表达人工任务和流转，Java 执行服务步骤。单纯在对话中追问一句有歧义的指标，沿用会话交互即可。[Camunda 人工任务](https://docs.camunda.io/docs/components/modeler/bpmn/user-tasks/) |

## 怎样验证是否值得引入编排

1. **先比较答案。** 固定同一个模型、环境和指标构建，准备唯一命中、同名歧义、查无结果、只问定义、同时问定义和维度的样例。逐项核对指标、公式、单位、维度及应当澄清的问题。记录有依据的正确答案比例、业务模型调用数和端到端耗时，对比现有循环与组合读取。
2. **再比较运行行为。** 用受控的模型回复和工具回执验证调用参数，再用真实端点验证流式回复。覆盖工具失败、构建变化、轮中补充、流式工具参数只到一半就断开。核对工具是否执行、回执是否完整、最终回答是否与回执一致。已有运行测试、资产会话测试和调用统计可以复用。[AgentRunnerTest](../backend/app/src/test/java/com/datagent/agent/AgentRunnerTest.java) · [PlatformAssetConversationTest](../backend/app/src/test/java/com/datagent/assets/PlatformAssetConversationTest.java) · [统计字段](../README.md)
3. **按故障恢复要求决定是否上引擎。** 已保存的聊天摘要能帮助下轮对话，工具回执能证明某次执行结果；若新增要求是进程重启后从一个特定业务步骤继续，就要验证该步骤的持久化状态及恢复点。涉及 Git 推送时，应专测“远端已成功、本地回执尚未保存”这个窗口。现有建模会话已有提交核对和回归测试，可作为验收基线。[Git 写入恢复测试](../backend/app/src/test/java/com/datagent/session/GitEditRecoveryIntegrationTest.java) · [Temporal Activity 幂等性](https://docs.temporal.io/activity-definition)
