# backend/tool 强类型入参与出参 Implementation Plan

> **For agentic workers** · **REQUIRED SUB-SKILL** · Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal**

让 18 个普通工具的 `execute` 签名和数据类型直接说明每个输入、输出字段，保持 `ToolCallback.call` 的既有行为。

**Architecture**

`AbstractTool<I, O>` 复用普通工具的解码、调用和编码。固定结构由所属业务模块直接构造类型，Git 和查询工具各自保留现有上下文、校验和异常语义。`call` 仍向运行时提供原有字符串。

**Tech Stack**

Java 17、Spring AI 2.1.0、项目已有 Jackson 2/3、JUnit Jupiter、JDK HttpServer、Maven Wrapper。

**Spec**

[已确认的方案 B](../specs/2026-12-12-typed-tool-contracts-design.md) · `docs/superpowers/specs/2026-12-12-typed-tool-contracts-design.md`。执行前同时阅读设计与本计划。

## Global Constraints

- `call(String)` 和 `call(String, ToolContext)` 保持既有工具名称、描述、注册、入参 Schema、默认值、校验顺序、错误内容和异常类型。数字、JSON 字符串和技能原文逐字对比。JSON 对象保留字段名、值类型、嵌套、缺失与显式 null，数组保序。
- `ask_user` 和 `startWorkFlow` 保持 `BatchControlTool` 路径。运行时、应用、数据库、前端、技能文档、外部协议均不变。
- 无业务逻辑的类型按使用域放入 `model`，每个类型一个顶层文件。遵循 `AGENTS.md`，生产和测试都禁用 `var` 和非 Builder 内部类型。不添加依赖、通用响应外壳或新的校验策略。
- 固定响应不用 Map 或 JSON 文本包装。动态键、单元格、未约定的平台字段按设计保留。账号、令牌和仓库上下文不得进入工具数据类型。
- 测试仅用本地样例、临时目录和回环地址上的 HTTP 替身。每个任务先用旧 `call` 得到通过的兼容用例，再增加证明当前缺少新类型的失败断言。

## Review Focus

1. 多行 Markdown、首尾空白和字面双引号不得被转义或裁掉。由任务 1 检查。
2. 无账号同时遇到非法 JSON 时，知识库返回原错误对象，沙箱抛原登录异常。由任务 2 检查。
3. 重复调用已提交的修改集不能再发一次提交，单文件撤销不能按整份丢弃编码。由任务 3 检查。
4. Git 最后一页的显式 null、缺省字段、带引号和多字节文本的分页边界必须各自保持。由任务 4、5 检查。
5. 平台增加列属性、缺少字段或返回高精度数值时不能丢值。SQL 与指标的未知入参处理仍有差异。由任务 6、7 检查。

---

## 文件位置与执行约定

以下路径从仓库根目录计算。文件清单中的 `{A,B}.java` 表示 `A.java` 与 `B.java` 两个独立文件。

| 前缀 | 目录 | 职责 |
| --- | --- | --- |
| `M/` | `backend/model/src/main/java/com/dataagent/model/` | 业务入参、出参和嵌套数据 |
| `T/` | `backend/tool/src/main/java/com/dataagent/tool/` | 接口适配、执行与协议转换 |
| `J/` | `backend/tool/src/test/java/com/dataagent/tool/` | 外部格式和 Java 类型断言 |

每个任务在记录现有行为、验证新类型尚未实现（红）、验证重构通过（绿）三个阶段都运行根目录命令 `.\mvnw.cmd -pl backend/tool -am test`。红阶段须由新签名或新字段缺失引起，绿阶段须看到 `BUILD SUCCESS`、零失败和零错误。提交前检查 `git diff --check`，仅按当前任务路径执行 `git add -- <文件>` 和 `git commit -m "<任务消息>" -- <文件>`。执行前已用 `.\mvnw.cmd -o -pl backend/app -am test` 建立基线，92 项通过，4 项因未启用 `naming.db.tests` 跳过，其中 `tool` 的 19 项全部通过。

### Task 1 - 统一适配计算、时间和技能读取

**文件与接口**

新增 `T/AbstractTool.java`、`M/calculation/CalculateResponse.java`、`M/time/{CurrentTimeResponse,ConvertTimeZoneResponse,DaysBetweenResponse}.java`、`M/skills/ReadSkillResponse.java`。修改 `T/{CalculateTool,CurrentTimeTool,ConvertTimeZoneTool,DaysBetweenTool}.java` 和 `T/skills/ReadSkillTool.java`。新增 `J/ScalarToolContractTest.java`，扩展 `J/skills/FileSystemSkillRegistryTest.java`。

输入使用同名 `*Arguments`。后续任务复用 `protected AbstractTool(Class<I> inputType)`、`protected I parse(String input)`、`public abstract O execute(I input, ToolContext context)`、`protected String serialize(O response)`。

- [x] 先运行 `preservesScalarEncoding` 和 `keepsReferenceVerbatim`。下列 `add` 是 1 加 2，`range` 跨闰日从 2024-02-28 到 2024-03-02，参考文件正文为 `"  \"a\"\n中\n"`。
  ```java
  assertEquals("3", calculator.call(add));
  assertEquals("\"3\"", days.call(range, context));
  assertEquals("\"日期格式无效，请使用 ISO 日期。\"", days.call(invalidDate));
  assertEquals(referenceText, skill.call(referenceInput));
  ```
- [x] 增加 `preservesTimeAndFailureCases`，断言 `assertEquals(-3L, Long.parseLong(json.readTree(days.call(reversed)).asString()))`、`assertEquals("Asia/Tokyo", ZonedDateTime.parse(json.readTree(now.call(tokyo)).asString()).getZone().getId())`、`assertEquals("\"2026-12-03T13:30:00+09:00[Asia/Tokyo]\"", convert.call(fromNewYork))` 和 `assertThrows(ArithmeticException.class, () -> calculator.call(divideByZero))`。源时间为 `2026-12-02T23:30:00-05:00`。
- [x] 添加 `returnsTypedScalarValues`，断言 `assertEquals(3L, days.execute(dates, context).days())`、`assertEquals(new BigDecimal("3"), calculator.execute(sum, context).result())`、`assertEquals(referenceText, skill.execute(reference, context).content())`。运行红阶段。
- [x] 实现基类。仅保存输入类型，默认用 `JsonHelper` 读写。单参入口委托双参入口，后者只执行一次 `execute`。保留各工具的 `getToolDefinition()` 与构造依赖。
- [x] 五个工具按设计表分别实现具体的 `execute` 签名。响应字段为 `BigDecimal result`、两个时间响应各自的 `String dateTime, String error`、`Long days, String error`、`String content`。按设计选择字段编码，保留 DECIMAL128、零除异常、时间错误文本和技能读取异常。验证当前时间能按请求时区解析、跨日转换及负天数。
- [x] 运行绿阶段并提交 `refactor: 明确计算时间和技能工具的输入输出`。

### Task 2 - 保留知识检索与 Python 沙箱的不同错误路径

**文件与接口**

新增 `M/sandbox/RunPythonArguments.java`。修改 `M/knowledge/SearchKnowledgeResponse.java`、`T/knowledge/SearchKnowledgeTool.java`、`T/sandbox/RunPythonTool.java`、`J/knowledge/SearchKnowledgeToolTest.java`、`J/sandbox/RunPythonToolTest.java`。继承任务 1 的基类，使用现有 `KnowledgeRetriever` 和 `SandboxExecutor`。

- [x] 增加 `missingAccountPrecedesMalformedInput` 和 `emptyHitsAndFilesKeepTheirShapes`，先在旧工具验证。
  ```java
  assertEquals("{\"error\":\"缺少当前账号上下文，无法检索知识库\"}", search.call("{"));
  assertEquals("请登录后执行 Python 脚本。", assertThrows(IllegalArgumentException.class, () -> python.call("{")).getMessage());
  assertEquals(json.readTree("{\"query\":\"GMV\",\"hitCount\":0,\"hits\":[]}"), json.readTree(search.call(query, context)));
  assertEquals("/file", json.readTree(python.call(script, context)).at("/files/0/downloadUrl").asString());
  ```
- [x] 追加 `assertEquals(0, search.execute(args, context).hitCount())` 和 `assertEquals("ok", python.execute(new RunPythonArguments("pass"), context).stdout())`。运行红阶段。
- [x] 实现 `SearchKnowledgeResponse execute(SearchKnowledgeArguments input, ToolContext context)`。按现有读取规则构造入参，保留 query 去空白、空白知识库 ID、非整数 topK 取默认值与 1 至 10 裁剪。响应为 `String query, Integer hitCount, List<KnowledgeSearchHit> hits, String error`，仅顶层省略无值属性。直接用命中类型，保留动态 `setCatalog` 及原检索异常文本。
- [x] 实现 `SandboxResult execute(RunPythonArguments input, ToolContext context)`，复用 `SandboxFile`。在解码为 `RunPythonArguments(String code)` 前按原逻辑检查账号、唯一字符串字段和 UTF-8 上限 65536 字节，不让类型强转接受数值。
- [x] 运行绿阶段并提交 `refactor: 明确检索和沙箱工具契约`。

### Task 3 - 让 Git 修改集服务直接返回具名结果

**文件与接口**

新增 `M/git/{GitChangeSetResponse,GitChangedFile,GitDiffResponse,GitDiffEntry,GitDiscardResponse,GitDiscardMessage}.java`。修改 `T/git/GitChangeSetService.java`、`J/git/GitChangeSetNamingContractTest.java`。新增 `J/git/{GitChangeSetToolTest,InMemoryGitChangeSetRepository}.java`。现有五个工具仍可序列化服务返回值，任务 5 再迁移入口。

- [x] 用内存仓库和 JDK `HttpServer` 在 `preservesDraftAndCommitReceipts` 中验证当前 `call`。启动、编辑、差异、撤销、提交使用 `GitToolContext.forTurn`。模拟合法 40 位 SHA 的 201 提交和另一次独立的 409 拒绝，检查异常原因中的 `code/message`。
  ```java
  assertTrue(single.has("changeSetId"));
  assertEquals(json.readTree("{\"message\":\"已放弃草稿，远端未改变。\"}"), discarded);
  assertEquals("COMMITTED", committed.path("status").asString());
  assertEquals(committed, repeated);
  assertEquals(1, successfulPosts.get());
  assertEquals("COMMIT_REJECTED", rejected.path("code").asString());
  assertTrue(diff.has("diffs") && diff.has("repository") && diff.path("committedSha").isNull());
  ```
- [x] 把 `diffKeepsLegacyKeysAndCharacterLimit` 的 Map 访问改成 `GitDiffResponse result = service.diff("session-1", userId, null)`、`assertTrue(result.diffs().get(0).truncated())`、`assertEquals(16384, result.diffs().get(0).diff().length())`、`assertEquals("owner/repo", result.changeSet().repository())`，保留分支断言。运行红阶段。
- [x] 保持方法参数。`begin/edit/commit/describe` 返回 `GitChangeSetResponse`，按设计声明八个摘要字段，`status` 使用 `GitChangeSetStatus`，`files` 为 `List<GitChangedFile>`，每项含 `path/operation`。`diff` 返回 `GitDiffResponse(@JsonUnwrapped GitChangeSetResponse changeSet, List<GitDiffEntry> diffs)`，差异项含 `path/operation/diff/truncated`。断言序列化后 `diffs` 与 `repository` 同级。
- [x] `discard` 返回顶层 sealed 接口 `GitDiscardResponse`，由摘要和 `GitDiscardMessage(String message)` 实现。保留现有状态转换和提交确认，确认未提交时 `committedSha/commitUrl` 的字段存在性。
- [x] 运行绿阶段并提交 `refactor: 使用具名 Git 修改集和差异结果`。

### Task 4 - 让 Git 快照、分页和分支返回具名条目

**文件与接口**

新增 `M/git/{GitSnapshotResponse,GitBranchesResponse,GitBranchesData,GitListData,GitListEntry,GitReadData,GitReadLine,GitSearchData,GitSearchMatch}.java`。修改 `T/git/{GiteaClient,GitRepository,GitRepositorySnapshot,GitResultPageAccumulator,GitReadLinesCollector,GitSearchMatchCollector}.java`。新增 `J/git/GitSnapshotToolTest.java`，复用任务 3 的内存仓库。

- [x] 先验证 `preservesRemoteDraftAndPagination`。用 51 个条目、201 行文件、路径和内容搜索构造本地回执。用含引号与中文的命中项在 16 KiB 边界记录旧版的下一页索引。分支测试覆盖有无 `Link` 下一页。
  ```java
  assertEquals(50, firstList.at("/data/nextOffset").asInt());
  assertTrue(lastList.at("/data/nextOffset").isNull());
  assertEquals(201, firstRead.at("/data/nextLine").asInt());
  assertTrue(lastRead.at("/data/nextLine").isNull());
  assertTrue(lastBranches.at("/data/nextPage").isMissingNode());
  assertFalse(draft.has("commitSha"));
  assertEquals("draft", draft.path("view").asString());
  assertEquals(1, byPath.at("/data/matches/0").size());
  assertEquals("前一行", byContent.at("/data/matches/0/before").asString());
  assertEquals("后一行", byContent.at("/data/matches/0/after").asString());
  ```
- [x] 新增 `typedSnapshotEntries`，用 `assertEquals(1, snapshot.read(path, 1, null).data().lines().get(0).line())`、`assertEquals(path, snapshot.search(path, "path", null, 0).data().matches().get(0).path())` 验证具体字段，运行红阶段。
- [x] `GiteaClient.branches(String, int)` 与 `GitRepository.branches(int)` 返回 `GitBranchesResponse(String repository, GitBranchesData data)`。`GitBranchesData` 含 `List<String> branches, Long nextPage`，仅缺省下一页时省略该属性。
- [x] `GitRepositorySnapshot.result(D data)` 返回 `GitSnapshotResponse<D>`，按设计区分远端与草稿。`list/read/search` 参数不变，`D` 依次为 `GitListData/GitReadData/GitSearchData`。成员名沿用设计表，条目类型分别为 `GitListEntry(path,type)`、`GitReadLine(line,text)`、`GitSearchMatch(path,line,text,before,after)`。只省略缺省的搜索上下文、路径命中的非路径字段和无值的 `suggestedPath`。
- [x] 将分页器改为 `GitResultPageAccumulator<T>`。`void add(T item, String... values)` 按旧算法估算字节数，行号按十进制字符串传入，每项 80 加上各非空值经 `JsonStringEncoder.quoteAsUTF8` 的长度。`Integer nextOffset()` 保留越界检查，结果对象取有类型的 `items`。两个收集器直接生成命中项与行，保留扫描通过后才合并命中的行为。
- [x] 运行绿阶段并提交 `refactor: 明确 Git 浏览与分页数据结构`。

### Task 5 - 统一九个 Git 工具的类型签名与错误编码

**文件与接口**

新增 `M/git/GitToolError.java`。修改 `T/git/AbstractGiteaTool.java`、`T/git/Git{Branches,List,Read,Search,BeginEdit,Edit,Diff,Discard,Commit}Tool.java`、`J/git/{GitSnapshotToolTest,GitChangeSetToolTest}.java` 和 `J/ToolSchemaContractTest.java`。使用任务 1 的基类和任务 3、4 的结果类型。

- [x] 用 `gitFailuresKeepTheirOriginalCause` 验证单参、双参和快照建立后的错误，解析 `failure.getCause().getMessage()`。单参缺上下文优先，双参 `git_branches` 先查上下文，其余八个先解析。测试数字字符串与尾随 JSON 仍被拒绝。
  ```java
  assertEquals("MISSING_TOOL_CONTEXT", noContext.path("code").asString());
  assertEquals("INVALID_ARGUMENT", badPage.path("code").asString());
  assertEquals("NOT_FOUND", missingFile.path("code").asString());
  assertEquals(head, missingFile.path("commitSha").asString());
  ```
- [x] 在现有 Schema 用例为九个工具逐一加编译期类型断言。以 `AbstractTool<GitReadArguments, GitSnapshotResponse<GitReadData>> read = new GitReadTool(repositories)` 为例，复用原有 `check`，另断言 `assertEquals(path, read.execute(args, context).data().path())`。运行红阶段。
- [x] `AbstractGiteaTool<I,O> extends AbstractTool<I,O>` 接收 `ToolDefinition` 和 `Class<I>`。保留严格的 Jackson 2 参数解码、单参报错与异常翻译。`GitToolError` 声明 `code/message/missingFields/repository/branch/commitSha`，省略空缺项，仍由 `ToolExecutionException` 包装。
- [x] 九个类按设计表实现 `public O execute(I input, ToolContext context)`，分别返回任务 3、4 的类型。快照已建立时由该次调用的局部变量提供错误信息。保持分支页码 1、起始行 1、列表与搜索偏移 0 和原有构造器。
- [x] 运行绿阶段并提交 `refactor: 将 Git 工具接入强类型执行接口`。

### Task 6 - 明确查询平台响应并验证无损编码

**文件与接口**

新增 `M/metric/{QueryColumn,QueryScope,QuerySqlResponse,QueryMetricsResponse}.java`、`T/metric/QueryResponseMapper.java`、`J/metric/QueryResponseContractTest.java`。修改 `T/metric/{QuerySqlTool,QueryMetricsTool}.java`。复用 `DeployedQueryClient.JSON_MAPPER` 与现有部署校验。

- [x] 用本地 HTTP 服务在 `keepsPlatformPayloads` 验证原有回执。SQL 返回列 `name=amount,type=DECIMAL`、附加属性 `scale=2`、行中含高精度小数、0 和 null，指标返回附加顶层字段与时间范围。EXPLAIN 只含构建、SQL 和工具补充的作用域。
  ```java
  assertEquals(expectedSql, json.readTree(sqlText));
  assertTrue(sqlText.contains("123456789012345678.91"));
  assertEquals(2, expectedSql.at("/columns/0/scale").asInt());
  assertEquals(buildId, explain.at("/scope/buildId").asString());
  assertFalse(explain.has("rows"));
  ```
- [x] 增加 `mapsKnownFieldsAndKeepsExtensions`，断言 `assertEquals("amount", QueryResponseMapper.sql(raw).columns().get(0).name())` 和 `assertEquals(expected, json.valueToTree(QueryResponseMapper.metrics(rawMetrics, scope)))`。增加显式 null、字段缺失、意外列形态和空行数组用例，运行红阶段。
- [x] 按设计声明响应。`columns` 为 `List<QueryColumn>`，`rows` 为 `List<List<JsonNode>>`，`resultTruncated` 为 `Boolean`。`QueryScope` 含 `environmentId/environmentName/buildId/businessTimezone`。平台扩展用对应层级的 `Map<String, JsonNode>` 与 `@JsonAnyGetter`，只装未建模、显式 null 或与既定形态不符的字段，相同键只输出一次。
- [x] 在 `QueryResponseMapper` 实现 `static QuerySqlResponse sql(ObjectNode result)` 和 `static QueryMetricsResponse metrics(ObjectNode result, QueryScope scope)`。用原解析器保持精度，保留无时区时 `scope.businessTimezone` 的原有值，指标作用域覆盖同名平台字段。两个查询工具在原序列化点使用具名响应。
- [x] 运行绿阶段并提交 `refactor: 声明查询回执并保留平台扩展字段`。

### Task 7 - 迁移查询入参并完成全部工具回归

**文件与接口**

新增 `M/metric/{QuerySqlArguments,QueryMetricsArguments,MetricDimension,MetricGroup,MetricFilter,MetricOrder}.java`。修改 `T/metric/{AbstractDeployedQueryTool,QuerySqlTool,QueryMetricsTool}.java` 和 `J/metric/{QueryToolModeContractTest,QueryResponseContractTest}.java`、`J/ToolSchemaContractTest.java`。接入任务 1 的基类和任务 6 的响应映射。

- [ ] 先用 `preservesQueryRequestAndFailureOrder` 捕获真实发给本地替身的 POST。覆盖 SQL 的 PREVIEW、未知键、100001、错误构建，指标 QUERY、EXPLAIN、共享与逐指标维度绑定、排序、筛选值、部署变化。平台对对象筛选值返回 400 时仍由工具转达该错误。
  ```java
  assertEquals(Set.of("sql", "limit"), Set.copyOf(sqlBody.propertyNames()));
  assertEquals(1000, sqlBody.path("limit").asInt());
  assertEquals("QUERY", body.path("mode").asString());
  assertEquals(body.at("/groupBy/0/optionId"), body.at("/orderBy/0/fieldId"));
  assertTrue(body.at("/groupBy/1/bindings/sales_amount/optionId").isString());
  assertEquals(originalValue, body.at("/filters/0/value"));
  assertTrue(unknownSql.getMessage().contains("SQL 查询不支持参数 extra"));
  assertEquals(0, postsForRejectedSql.get());
  assertTrue(platformError.getMessage().contains("HTTP 400"));
  ```
- [ ] 在 `ToolSchemaContractTest` 为剩余九个普通工具加上与任务 5 相同的编译期类型检查，覆盖设计表全部 18 对类型。断言 `assertEquals("PREVIEW", sqlSchema.at("/properties/mode/default").asString())`、`assertEquals(2, metricsSchema.at("/properties/groupBy/items/oneOf").size())`。补齐知识库、沙箱的 required 和 properties。运行红阶段。
- [ ] 两种入参均声明 `String environmentId, String expectedBuildId, String mode, Integer limit`。SQL 另含 `String sql`，指标另含 `List<String> metrics, List<MetricGroup> groupBy, List<MetricFilter> filters, String startTime, String endTime, List<MetricOrder> orderBy`。`MetricGroup` 表达 `dimension/grain` 或 `name/bindings`，绑定值为 `MetricDimension(dimension,grain)`。`MetricFilter(String dimension, String operator, JsonNode value)` 保留筛选值，排序用 `MetricOrder(fieldId,direction)`。
- [ ] `AbstractDeployedQueryTool<I,O> extends AbstractTool<I,O>` 先核对账号再解析对象。保留原始类型不符、显式 null 和额外字段供既有校验或平台转发，避免字符串转数字及缺省值覆盖 null。保留每次只取一次令牌、SQL 先本地校验、指标先选部署再验证模式和上限的顺序，使用任务 6 的 mapper 编码方式。
- [ ] 两个工具分别实现 `QuerySqlResponse execute(QuerySqlArguments input, ToolContext context)`、`QueryMetricsResponse execute(QueryMetricsArguments input, ToolContext context)`。按现有规则构造平台请求，沿用维度路径换算和查询后部署检查。模型侧使用原资源 Schema，令牌只留在本次调用。
- [ ] 运行绿阶段。再执行 `.\mvnw.cmd -pl backend/app -am test`，要求 `BUILD SUCCESS`、零失败和零错误，无新增跳过。确认 `ChatRuntimeTest` 的两种控制流、`KnowledgeToolScopeTest` 的账号隔离、`PythonSandboxConfigurationTest` 的注册开关和 `SandboxServiceTest` 的异常标记通过。
- [ ] 检查 `git diff --stat 6926bed` 及 `git status --short`。逐一比对 18 个普通工具和 2 个控制工具的名称、构造方式与注册注解，核对 `git diff --check 6926bed`，确认生产变更限定在 `model` 与 `tool`。仅提交本任务文件，消息为 `refactor: 统一 SQL 和指标查询的强类型调用`。
