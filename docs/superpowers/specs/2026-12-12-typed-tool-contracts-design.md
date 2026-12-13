# backend/tool 的强类型入参与出参

2026-12-12 · 方案 B · 已确认

## 目标与边界

开发者打开任一工具，能从 `execute` 的签名跳到输入、输出及嵌套字段的定义。Agent 通过 `AgentTool` 执行工具，Spring AI 通过 `ToolCallback` 获取工具定义。模型、聊天记录、工作流和前端收到的内容保持兼容。

`backend/tool` 下的工具统一继承 `AbstractTool<I, O>`。`ask_user` 返回 `AwaitUserInputResult`，`memory_upsert` 和 `memory_delete` 返回 `MemoryWriteResponse`，`startWorkFlow` 返回 `WorkflowHandoffResult`。`memory_search` 和其他普通工具返回各自的业务结果。

保留工具名称、描述、注册方式、入参 Schema、校验规则、默认值、业务行为及错误传递方式。保留批次暂停、恢复和接管行为，不改数据库、前端或外部平台接口。不新增输出 Schema 服务、通用状态码或统一 JSON 外壳。

## 方案选择（Approaches）

| 方案 | Java 业务方法 | `call()` 的返回内容 | 取舍 |
| --- | --- | --- | --- |
| A | 具名入参、出参 | 所有普通工具都返回 JSON 对象 | 业务对象可直接序列化，但计算、时间和技能正文的格式会改变 |
| B，用户已选 | 具名入参、出参 | 保留各工具原有的数字、JSON 字符串、原文或 JSON 对象 | 个别工具需要从响应中取出一个字段再编码，现有调用方无需迁移 |

例如相隔三天时，Java 业务结果中的 `days` 为数值 3，`call()` 仍输出包含双引号的 `"3"`。计算结果 3 仍输出 `3`。技能正文中的换行、引号和首尾空白原样保留。

## Java 接口与职责

`com.dataagent.model.tool.AgentTool` 继承 Spring AI 的 `ToolCallback` 并声明 `invoke`，由 `com.dataagent.tool.AbstractTool<I, O>` 统一实现。Agent 只注册 `AgentTool` 类型的 Bean。每个工具的具体类显式声明入参和出参。以读取 Git 文件为例，开发者可以从方法签名直接找到文件行、行号和续读位置的定义。

```java
public GitSnapshotResponse<GitReadData> execute(GitReadArguments input, ToolContext context)
```

- 运行时通过 `invoke(ToolCall, ToolContext)` 调用项目工具。每次调用复制批次上下文，使用原始调用 ID 覆盖 `AgentRunContext.TOOL_CALL_ID`。普通业务结果经 `serialize` 编码后形成 `ToolReceiptResult`，控制结果直接交给批次执行器。
- `call(String)` 和 `call(String, ToolContext)` 仅用于字符串回执，不允许序列化暂停或接管结果。两个入口共用 `executeInput`，默认按 `parse`、`execute` 的顺序执行。需要优先校验账号或翻译领域异常时覆盖 `executeInput`。
- `execute(I, ToolContext)` 返回具体业务类型。无上下文依赖的工具忽略上下文。需要账号和会话的工具沿用原有来源与检查，禁止从模型入参读取这些信息。共享工具实例不存储单次调用状态。
- 产生固定结构响应的服务、快照和收集器直接构造相应类型。禁止用 `Response(Map<String, Object> data)`、`Response(String json)` 代替字段定义，也不先构造 Map 再整包转成 DTO。用于缓存、索引和按动态键查找的 Map 保留。
- 无业务逻辑的类型放在 `backend/model` 对应的 `com.dataagent.model.<使用域>` 下，每个类型一个顶层文件。复用现有 Arguments 和适用的结果类型。业务与编码逻辑留在 `backend/tool`。生产和测试代码均遵守仓库的显式类型与顶层类型规则。
- 保留当前生成或手写的 `inputSchema`，包括 `skill_name`、指标的 `oneOf` 和筛选条件约束。新参数对象与现有 Schema 对齐。无需通过泛型反射推断工具定义。

## 普通工具契约

以下是建议的 Java 类型。表中最后一列描述当前对外格式，作为验收依据。

| 工具 | 入参 | 业务出参 | `call()` 的内容 |
| --- | --- | --- | --- |
| `calculate` | CalculateArguments | CalculateResponse | `result` 按 BigDecimal 输出 JSON 数字，保留原有精度 |
| `current_time` | CurrentTimeArguments | CurrentTimeResponse | 指定时区的 ISO 8601 时间或原错误提示，均为 JSON 字符串 |
| `convert_time_zone` | ConvertTimeZoneArguments | ConvertTimeZoneResponse | 转换到目标时区的 ISO 8601 时间或原错误提示，均为 JSON 字符串 |
| `days_between` | DaysBetweenArguments | DaysBetweenResponse | 有符号天数字符串或原错误提示，均按 JSON 字符串编码 |
| `read_skill` | ReadSkillArguments | ReadSkillResponse | 直接返回 `content` 中的技能正文或指定参考文档原文 |
| `run_python` | RunPythonArguments | SandboxResult | 顶层 `exitCode/stdout/stderr/files`，文件沿用 SandboxFile |
| `search_knowledge` | SearchKnowledgeArguments | SearchKnowledgeResponse | 成功为 `query/hitCount/hits`，失败仅有 `error` |
| `git_branches` | GitBranchesArguments | GitBranchesResponse | `repository` 及 `data.branches`，有下一页时才有 `data.nextPage` |
| `git_list` | GitListArguments | `GitSnapshotResponse<GitListData>` | 快照信息及 `data.entries/nextOffset` |
| `git_read` | GitReadArguments | `GitSnapshotResponse<GitReadData>` | 快照信息及 `data.path/startLine/endLine/totalLines/lines/nextLine` |
| `git_search` | GitSearchArguments | `GitSnapshotResponse<GitSearchData>` | 快照信息及 `data.matches/nextOffset`，可能有 `data.suggestedPath` |
| `git_begin_edit` | GitBeginEditArguments | GitChangeSetResponse | 修改集摘要 |
| `git_edit` | GitEditArguments | GitChangeSetResponse | 修改集摘要 |
| `git_diff` | GitDiffArguments | GitDiffResponse | 修改集摘要的全部顶层字段及 `diffs` |
| `git_discard` | GitDiscardArguments | GitDiscardResponse | 撤销单文件返回修改集摘要，整份放弃仅返回 `message` |
| `git_commit` | GitCommitArguments | GitChangeSetResponse | 修改集摘要，含 `committedSha` 和 `commitUrl` |
| `query_sql` | QuerySqlArguments | QuerySqlResponse | 保留平台原有 JSON 对象，含顶层 `buildId` |
| `query_metrics` | QueryMetricsArguments | QueryMetricsResponse | 保留平台字段及工具补充的 `scope`，支持 QUERY 和 EXPLAIN |

### 计算、时间、技能、沙箱和知识库

时间响应分别用 `dateTime` 或 `Long days` 表达成功值，用 `error` 表达已有的业务错误，二者只有一个有值。适配时取出对应值，保留现有提示内容。除零异常和读取技能失败仍沿原异常路径传递。沙箱的 `code` 仍只接受唯一字符串字段，按 UTF-8 字节校验 64 KiB 上限。

知识检索沿用现有 `SearchKnowledgeArguments`，保留空值、UUID、默认 topK 和 1 至 10 的裁剪行为。仓库内未使用的 `SearchKnowledgeResponse(status, message, hits)` 与真实回执不一致，改为具名的 `query`、`Integer hitCount`、`List<KnowledgeSearchHit> hits` 和 `error`。只输出对应分支的字段，零命中保留 `hitCount=0` 和空列表。每次 Agent 执行时，`setCatalog` 通过 `ToolSchemaGenerator` 把当前账号的知识库 ID、名称、简介和文档数追加到 `knowledgeBaseId.description`，并用对应的 UUID 列表设置 `knowledgeBaseId.enum`。目录为空时省略枚举，未传 ID 时搜索当前账号全部知识库。

### Git

- `GitRepositorySnapshot` 的列表、读取、搜索复用同一快照结构。远端包含 `repository/branch/commitSha/data`，草稿包含 `repository/branch/baseCommitSha/view/data` 且 `view` 为 `draft`。末页的 `nextOffset` 和末行的 `nextLine` 保留显式 null，不能全局忽略空值。
- 目录项声明 `path/type`，文件行声明 `line/text`。路径搜索命中只含 `path`，内容命中还含 `line/text` 和可选的 `before/after`。收集器使用具名条目，保留原有分页、UTF-8 限额、匹配计数及截断规则。分支列表由 `GiteaClient.branches` 起直接返回具名结构。
- `GitChangeSetService` 返回的摘要含 `changeSetId/repository/branch/baseCommitSha/status/files/committedSha/commitUrl`。文件项为 `path/operation`，差异项另有 `diff/truncated`。摘要里的未提交字段按原样保留。内部远端提交结果 `GitCommitResult` 仍只承担远端调用结果的职责。
- 单文件和整份放弃可用两个顶层实现表达 `GitDiscardResponse` 的两种返回形态，前者复用 `GitChangeSetResponse`。序列化时不加类型标记。Git 错误用具名字段 `code/message`、可选 `missingFields` 和可用时的快照信息，继续作为 `ToolExecutionException` 原因中的 JSON 文本传递。
- `DbtModelingWorkflow.reviewDiff` 和 `callCommit` 直接解析现有字符串，还从提交异常的原因中提取 `message`。保持这些调用无需改动，保留提交确认、草稿状态和异常语义。

### SQL 与指标平台

以 `backend/tool/src/main/resources/metric-platform` 两份 Schema 和现有工具行为为准。两种查询都声明 `environmentId`、`expectedBuildId`、`mode` 和 `limit`。SQL 查询另有 `sql`，指标查询另有 `metrics`、`groupBy`、`filters`、`startTime`、`endTime` 和 `orderBy`。分组分别表达共享维度与按指标名绑定的维度，后者可用 `Map<String, MetricDimension>` 表达 `bindings`。筛选值允许标量或 IN 列表，保留数字、布尔和字符串类型。

工具入参与发给平台的请求分开处理。保留 SQL 仅提交 `sql/limit`、指标维度路径转换为 `optionId`、构建选择和查询后部署检查。保留现有默认值及 100000 行上限。两个工具的 `execute` 都接收具名参数对象并返回具名响应。

本设计建议按以下规则处理平台动态字段。

- 保留本地校验和平台校验的分工与顺序。SQL 仍在本地拒绝未知参数。指标工具原本会转交平台的字段和值继续原样转交，不因绑定 DTO 而提前拒绝、静默丢弃或转换类型。例如 `MetricFilter` 明确声明 `dimension/operator/value`，多种取值共用的 `value` 用 `JsonNode` 保留原值。即使传入对象，仍由平台按原流程处理。
- 响应显式声明 `buildId`、可用的 `commitSha`、`columns`、`rows`、`resultTruncated` 等字段。历史 SQL 测试样例（`a15adac^` 的 `QuerySqlToolTest`）中，`columns` 是对象列表，每列的 `name` 与 `type` 为字符串。按此定义 `QueryColumn`，并保留平台附带的列属性。行用 `List<List<JsonNode>>` 表达有序的动态单元格，保留大数与小数精度。
- 指标响应另含可选 `sql`、`normalizedTimeRange`、`businessTimezone` 和具名的 `scope(environmentId, environmentName, buildId, businessTimezone)`。EXPLAIN 不强行补查询行。仓库没有定义 `normalizedTimeRange` 的内部结构，先将该字段声明为 `JsonNode`，避免猜测键名。
- 仅对平台未定义的扩展内容保留原始 JSON 字段。编码时把额外属性放回所在层级，保留缺失和显式 null 的差异。不能因平台增加属性或返回未覆盖的字段形态使原本可用的回执解析失败。

## 验收与验证

1. 先为现有 `call` 建立回归样例，再迁移每组工具。对数字、JSON 字符串和原文逐字比较。动态时间检查时区、偏移和格式。JSON 对象按字段、类型、嵌套、数组顺序和空值比较，对象键顺序及排版不作为协议。错误用例区分返回文本、返回错误对象和抛出异常，保留异常类型、业务提示及所需原因链。
2. 为 18 个普通工具验证具体的 `execute` 入参和返回类型，并测试代表性嵌套字段。保留现有 Schema 断言，补齐手写 Schema、上下文缺失、两种 `call` 重载和控制流执行路径。Git 保留严格解析与原校验顺序。运行时区分 `ToolExecutionException` 与其他异常，不能统一吞异常或更改错误标记。
3. Git 覆盖远端与草稿、路径与内容命中、续页和结束、单文件与整份放弃、差异截断、提交成功与错误。把现有对 Service 的 Map 断言改为类型访问，并另测 `call` 的 JSON。知识库验证成功、空结果、错误和账号隔离。沙箱验证前端读取的顶层字段。技能验证原文和参考文档。
4. 使用本地 HTTP 测试替身验证 SQL、指标查询与 EXPLAIN。覆盖请求体、默认值、维度绑定、部署变更、列扩展属性、时间范围、额外响应字段、缺失与 null、大数和小数。另用对象形式的 `filters[].value` 验证指标工具仍提交原值并传递平台错误，用 SQL 未知参数验证本地拒绝。不访问真实平台或提交真实仓库。
5. 在仓库根目录执行 `.\mvnw.cmd -pl backend/tool -am test` 和 `.\mvnw.cmd -pl backend/app -am test`，同时验证运行时与应用现有用例。检查变更范围，确保普通工具在 Spring 中仍按原名称被发现。

## 留给实现阶段的选择

具体辅助类型名称、逐字段序列化注解和测试数据组织可依照现有代码决定。仅在重复逻辑确实相同处提取公共方法。任何需要改变现有回执形态、错误路径或调用方的方案都超出本次约定。
