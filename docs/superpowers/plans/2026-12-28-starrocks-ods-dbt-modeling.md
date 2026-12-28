# StarRocks ODS 数据源与 dbt 建模 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 用户从账号配置中手动选择一个 StarRocks ODS 源，Agent 在指定 schema 内读取真实表结构、执行只读查询，并将有依据的 dbt 改动交给用户审阅。

**Architecture:** Agent 在 PostgreSQL 中保存账号配置与会话绑定，每轮运行只携带所选来源的公开信息和版本。三个 ODS 工具通过后端解析凭据、核对原生表目录、验证语法树并执行受限 SQL。现有 dbt 工作流继续负责 Git 草稿与批准后的提交，指标平台负责部署。

**Tech Stack:** Java 17、Spring Boot 4.2.0、Spring AI 2.1.0、MyBatis-Plus、Flyway、PostgreSQL、MySQL Connector/J、JSqlParser 5.2、JUnit Jupiter、Testcontainers、React 19、TypeScript、Vitest。

**Spec:** [已确认的 StarRocks ODS 与 dbt 建模设计](../specs/2026-12-28-starrocks-ods-dbt-modeling-design.md) · 基准 `c240020`。执行前同时阅读设计和 [AGENTS.md](../../../AGENTS.md)。

## Global Constraints

- 一个账号多份配置，每份一个 schema，每个会话手动绑定一份。换源新建会话。仅支持 StarRocks `default_catalog` 的原生 ODS 表，排除系统库、视图、物化视图、外部表和外部 Catalog。
- 两个账号维度分开。Agent 登录身份决定配置所有权，ODS 只读凭据决定数据可见性。部署账号和环境归指标平台。保留 `query_sql`、`query_metrics` 的独立权限、Git 审阅和现有无源用法。
- `ods_list_tables` 默认 50、最多 100。`ods_query_sql` 输入最多 32 KiB，默认 100 行、最多 500 行。每个成功或失败回执的 UTF-8 JSON 最多 64 KiB。连接超时 5 秒，查询超时 15 秒。
- 密码只在后端按需解密。日志、SSE、模型、工具参数和快照不能携带连接秘密。查询结果可能进入模型、历史及摘要。禁止把真实样例写入 Git、长期记忆、外部搜索或 Python 沙箱。
- Java 变量显式声明，禁止 `var`。生产和测试禁止内部类型、匿名类与局部类，目标类静态 Builder 除外。纯数据对象放 `model` 对应使用域，数据库 Entity 放 `persistence.entity`。清晰表达业务规则，不添加吞错、猜测来源或越权回退。
- 隔离集成测试使用 StarRocks 3.5.19 与独立 PostgreSQL 测试 schema。模拟模型和 Git 远端，禁止把真实仓库、业务数据、账号或部署环境作为测试夹具。

## Review Focus

1. **跨标签页并发首选**。两页给同一会话选了不同的源，只有一份绑定生效，失败方不写消息、不自动重发，保留输入。见任务 5、11。
2. **地址被修改或查询途中撤销**。旧密码不得用于新地址，已失效的请求即使拿到结果也不能交给模型。见任务 4、8。
3. **名称相同的物理表与 CTE**。深层子查询中的跨库表不能被同名 CTE 遮蔽，合规的 CTE 引用不能被当成另一张实体表。见任务 6。
4. **超宽结果和中文多字节字符**。恰好达到行数上限不误报截断，超出字节预算时返回完整且可解析的 JSON。见任务 7。
5. **同批次先缺源再编辑**。拒绝之后的 `git_edit` 或 `ask_user` 不执行，之前已落盘的改动保留，用户可以继续处理草稿。见任务 9、12。

---

## 文件分工与执行顺序

这是一条从选择到建模的能力。按 1–5 建立配置、目录与会话绑定，6–8 接入查询与工具，9 接入工作流，10–11 完成用户交互，12 回放整条流程。后续任务按编号引用接口。文件清单使用以下仓库相对路径前缀，花括号展开为同一目录下的多个独立文件。

| 前缀 | 路径 | 职责 |
| --- | --- | --- |
| M | `backend/model/src/main/java/com/dataagent/model` | ODS 读写协议、会话与查询数据 |
| D | `backend/persistence/src/main/java/com/dataagent/persistence` | 数据源存取、会话行锁与绑定 |
| SQL | `backend/persistence/src/main/resources/db/migration` | 表结构、外键、软删除 |
| T | `backend/tool/src/main/java/com/dataagent/tool` | JDBC 连接、元数据、SQL 校验与三项工具 |
| A | `backend/app/src/main/java/com/dataagent/app` | 账号 API、短事务、依赖装配和 dbt 工作流 |
| R | `backend/runtime/src/main/java/com/dataagent/runtime` | 本次推理的选源信息、工具批次与节点收尾 |
| F | `frontend/src` | 设置表单、选择器、发送和历史恢复 |
| S | `skills` | 仓库内 Agent 的建模与取数指引 |

`AT`、`RT`、`TT` 对应 A、R、T，把 `src/main` 替换成 `src/test`。每个任务的 Files 先列产品文件，再列新增或扩展的测试。每步断言是要写进所列测试的关键行，局部变量由该用例的输入准备，不用为示例变量新增生产接口。

### 验证与提交约定

命令从仓库根目录运行。先用 `git status --short` 区分已有工作。撰写时工作区 `WorkflowGraph.java` 的 `return` 后残留未提交的 `Integer.MAX_VALUE`，不在 `c240020` 内。执行时使用干净的已提交基线，保留用户改动。下列 zsh 函数供各任务重复使用。

```bash
export JAVA_HOME="$(/usr/libexec/java_home -v 21)"
export PATH="$HOME/.cache/codex-runtimes/codex-primary-runtime/dependencies/node/bin:$PATH"

ods_java_tests() {
  local module="$1" tests="$2"
  shift 2
  sh ./mvnw -B -ntp -pl ":$module" -am "-Dtest=$tests" \
    -Dsurefire.failIfNoSpecifiedTests=false "$@" test
}
ods_web_tests() {
  (cd frontend && node node_modules/vitest/vitest.mjs run "$@")
}
```

- 本机用 JDK 21 运行 Maven，编译目标保持 Java 17。前端使用能加载本机 Rolldown 的 Node 24 和已有锁文件依赖。其他机器沿用等价工具链。`mvnw` 没有执行位，使用 `sh ./mvnw`。
- 后端基线命令为 `ods_java_tests app ChatApiNamingContractTest,ConversationViewMapperTest,PostgresConversationStoreContractTest,KnowledgeToolScopeTest,PlanToolScopeTest,WorkflowNodeContextTest,ChatRuntimeTest,ToolSchemaContractTest,GitChangeSetToolTest`，基准提交隔离副本通过 61 项。前端 `ods_web_tests src/history.test.ts src/App.navigation.test.tsx src/App.plan.test.tsx` 通过 12 项。
- 基准提交的 `web-search.properties` 默认开启联网搜索，`WebSearchToolScopeTest.mainAgentOffersWebSearchOnlyWhenEnabled` 期望默认关闭。无额外环境设置的 `sh ./mvnw -B -ntp test` 已复现此既有失败。仅为常规回归进程显式设置 `WEB_SEARCH_ENABLED=false`，同一基准提交的 `verify` 成功，282 项通过，34 项 PG 跳过。保留这项差异，不修改搜索配置或弱化断言。前端完整基线 64 项通过，类型检查和构建成功。
- **PG** 沿用 `PersistenceNamingIntegrationTest` 随机建库内 schema 及清理流程。设置专用测试库的 `NAMING_TEST_JDBC_URL`、`NAMING_TEST_DB_USER`、`NAMING_TEST_DB_PASSWORD`，不输出值，传 `-Dnaming.db.tests=true`。**SR** 使用可用的 Docker 引擎和 `-Dods.starrocks.tests=true`，由测试独占容器。
- 所有红灯必须来自指定断言或尚未定义的目标接口。绿色验证要看到指定测试实际运行、无失败、无错误、无跳过，Maven 输出 `BUILD SUCCESS`，Vitest 报告对应文件通过。环境错误单独记录。
- 每次提交把本任务实际改动的完整路径列入 zsh 数组 `files`，执行 `git add -- "${files[@]}"` 和 `git diff --cached --check -- "${files[@]}"`。下文的 `ods_commit "说明"` 使用下列按路径提交命令。不要带入他人改动。

```bash
ods_commit() {
  git commit -m "$1" -- "${files[@]}"
}
```

### Task 1: 账号数据源、版本与会话引用的持久化

**Files**

- 新增 `SQL/V33__ods_data_source.sql`、`D/entity/OdsDataSourceEntity.java`、`D/mapper/OdsDataSourceMapper.java`、`D/service/OdsDataSourcePersistenceService.java`
- 修改 `D/entity/ChatSessionEntity.java`、`D/service/ChatSessionPersistenceService.java`
- 扩展测试 `AT/persistence/PersistenceNamingIntegrationTest.java`

**Interfaces**

- Consumes 现有 `BaseEntity`、`ChatSessionPersistenceService.lock(UUID userId,String sessionId)`、V30 的软删除触发器。
- Produces `OdsDataSourcePersistenceService` 提供 `List<OdsDataSourceEntity> listOwned(UUID userId)`、`OdsDataSourceEntity findOwned(UUID userId,UUID id)`（未找到返回 null）、`void insertOwned(OdsDataSourceEntity row)`、`boolean updateOwned(OdsDataSourceEntity row,long expectedVersion)`、`boolean deleteOwned(UUID userId,UUID id,long expectedVersion)`。会话服务新增 `boolean bindOds(UUID userId,String sessionId,UUID id,long scopeVersion)`。

- [ ] **1.** **写失败测试** `odsOwnershipAndVersion` 用 `createUser()` 建 A、B，A 写入首版，断言 `assertNull(sources.findOwned(b,id))`、`assertFalse(sources.deleteOwned(b,id,1))`。改名及轮换密码后断言 `assertEquals(1L,after.getScopeVersion())`，旧版本更新为 false。换 schema 后断言 `assertEquals(2L,changed.getScopeVersion())`。`odsSoftDeletion` 断言 `assertNull(sources.findOwned(a,id))`，用 JDBC 直接断言原行密文已清空、账号删除同步清理、删会话不删源。
- [ ] **2.** **确认红灯** `ods_java_tests app PersistenceNamingIntegrationTest -Dnaming.db.tests=true` 应因缺少实体、存取方法或 V33失败。
- [ ] **3.** **迁移** 新建 `user_ods_data_source`，`id` 为 UUID 主键，`user_id` 引用账号，字段 `name/host/port/schema_name/username/password_ciphertext/config_version/scope_version` 加 BaseEntity 审计字段。两版从 1 开始，活动行按 `(user_id,name)` 唯一，另设 `UNIQUE(user_id,id)`。`chat_session` 增加成对可空的 `ods_source_id/ods_scope_version`，组合外键 `(user_id,ods_source_id)`，旧会话不回填。复用 `maintain_business_record_times`，给账号软删除增加独立触发器，仅清理所属源、密文和版本。
- [ ] **4.** **实现存取** 实体用显式 Getter/Setter，不生成带密文的字符串。更新按用户、ID、未删除和期望版本单条条件写入。配置版每次加一，范围版只在 host、port、schemaName 或 username 改变时加一。`bindOds` 只更新本人未绑定行。
- [ ] **5.** **验证数据库约束** `onlyFirstOdsBindingWins` 断言 `assertTrue(sessions.bindOds(a,s,id,1))`、`assertFalse(sessions.bindOds(a,s,id2,1))`。跨账号组合外键写入应抛 `DataIntegrityViolationException`。
- [ ] **6.** **验证通过** 重跑步骤 2。验证 PG 用例实际运行，旧软删除链和已有会话均正常。
- [ ] **7.** **提交** `ods_commit "feat: 按账号保存 ODS 数据源和会话引用"`

### Task 2: 受控 StarRocks 连接与真实测试环境

**Files**

- 修改 `backend/tool/pom.xml`、`backend/app/pom.xml`
- 新增 `M/ods/{OdsEndpoint,OdsProperties,OdsConnection}.java`、`T/ods/{StarRocksConnections,OdsException}.java`、`A/config/OdsConfiguration.java`
- 新增测试 `TT/ods/StarRocksConnectionsTest.java`、`AT/ods/{StarRocksFixture,OdsStarRocksIntegrationTest}.java`

**Interfaces**

- Consumes 服务端 `@ConfigurationProperties("app.ods")` 绑定 `app.ods.endpoints`，列表项 `OdsEndpoint(String host,int port,boolean allowPlaintext)`，默认禁止明文。`OdsProperties(List<OdsEndpoint> endpoints)` 为启动配置。
- Produces `OdsConnection(String host,int port,String schema,String username,String password)` 仅供后端短暂使用。`StarRocksConnections(List<OdsEndpoint> endpoints)` 暴露 `void validate(String host,int port,String schema)`、`Connection open(OdsConnection settings)`。`OdsException(String code,String message)` 只带公开错误，`String code()` 取分类。

- [ ] **1.** **写失败测试** `onlyConfiguredEndpoint` 对多地址、端口错配、URL 参数、系统库、空允许列表逐个断言 `assertThrows(OdsException.class, () -> connections.open(input))`。`hidesSecrets` 断言 `assertFalse(input.toString().contains(secret))`。`connectsToSelectedDatabase` 在测试连接上执行固定探针，断言 `assertEquals("ods_shop",row.getString(1))`。
- [ ] **2.** **确认红灯** `ods_java_tests app StarRocksConnectionsTest,OdsStarRocksIntegrationTest -Dods.starrocks.tests=true` 应因尚无连接实现或测试夹具失败。
- [ ] **3.** **装配** tool 增加 `com.mysql:mysql-connector-j`，app 增加测试范围 `org.testcontainers:testcontainers`，版本跟随 Boot BOM。`OdsConfiguration` 注册属性与连接工厂。未设列表时普通聊天正常，ODS 连接不可用。允许的 endpoint 按规范化单主机和精确端口匹配，拒绝系统 schema、路径和驱动参数。
- [ ] **4.** **连接** 用驱动的结构化连接属性设置主机、端口、数据库和账号。`sslMode=VERIFY_IDENTITY`，仅明确的隔离测试端点可用 `DISABLED`。设置 `connectTimeout=5000`、`socketTimeout=15000`、`allowMultiQueries=false`、`allowLoadLocalInfile=false`。一次操作独占连接并关闭。认证、权限、超时和不可达分别返回稳定业务错误，异常消息不拼接驱动原文。
- [ ] **5.** **建隔离夹具** `OdsStarRocksIntegrationTest` 用 `@EnabledIfSystemProperty(named="ods.starrocks.tests",matches="true")`。顶层 `StarRocksFixture implements AutoCloseable` 启动 `starrocks/allin1-ubuntu:3.5.19`，映射 9030，等待 FE 和单副本表可用。容器内建 `ods_shop.orders` 和 `other.orders`，订单 ID 分别为 101 与 999。创建只读单库与可读两库的临时账号，提供 `OdsConnection reader(boolean bothSchemas)` 和 `StarRocksConnections connections()`。销毁只针对本次容器。
- [ ] **6.** **验证通过** 重跑步骤 2。连接错误中不出现用户名、目标地址、密码。真实 SR 测试可见所选库。
- [ ] **7.** **提交** `ods_commit "feat: 限定 StarRocks 连接目标并加入隔离测试"`

### Task 3: 将目录查询限定在授权的原生表

**Files**

- 新增 `M/ods/{OdsTable,OdsColumn,OdsPage,OdsTableDetail}.java`、`T/ods/{StarRocksCatalog,OdsDdl}.java`
- 修改 `A/config/OdsConfiguration.java`
- 新增测试 `TT/ods/OdsDdlTest.java`，扩展 `AT/ods/{StarRocksFixture,OdsStarRocksIntegrationTest}.java`

**Interfaces**

- Consumes 任务 2 的独占 `Connection` 和已核对的 `OdsConnection.schema()`。
- Produces `StarRocksCatalog` 的 `long count(Connection db,String schema)`、`OdsPage<OdsTable> list(Connection db,String schema,String keyword,int offset,int limit)`、`String requireTable(Connection db,String schema,String table)`、`OdsTableDetail describe(Connection db,String schema,String table,int offset,int limit,boolean includeDdl)`。`OdsPage<T>(List<T> items,int offset,Integer nextOffset)`，`requireTable` 返回目录中精确匹配的单段实体名。

- [ ] **1.** **写失败测试** `restrictsDirectoryEvenForBroadReader` 用双库账号、同名表、跨库视图及包含下划线的表名，断言 `assertEquals(List.of("orders"),names)`、`assertThrows(OdsException.class, () -> catalog.requireTable(db,"ods_shop","other.orders"))`。`readsOrderedColumns` 断言 `assertEquals("order_id",detail.columns().items().get(0).name())`、`assertEquals(1,detail.columns().nextOffset())`。`dropsUnsafeDdlProperties` 断言 `assertFalse(ddl.contains(secret))`。
- [ ] **2.** **确认红灯** `ods_java_tests app OdsDdlTest,OdsStarRocksIntegrationTest -Dods.starrocks.tests=true` 应因缺少目录与安全 DDL 读取失败。
- [ ] **3.** **统一目录** count、list、requireTable 复用同一组固定查询条件，绑定 `TABLE_SCHEMA`，核实 `tables`、`tables_config` 的内部表类型与引擎，排除 `materialized_views` 命中。按容器实测的原生表标识作正向判断。名称片段按字面匹配，按表名排序，多取一行算 nextOffset。禁止把 keyword 当 SQL 模式或把另一个库名带入目录查询。
- [ ] **4.** **描述表** `OdsTable(String name,String type,String comment)`，`OdsColumn(String name,int ordinal,String type,boolean nullable,String defaultValue,String comment)`。`OdsTableDetail(OdsTable table,OdsPage<OdsColumn> columns,String keyModel,String keyColumns,String partitionKey,String distributionKey,String ddl,String ddlNote)`。按 `ordinal_position` 分页，用完整类型。未确认的键和注释留空。
- [ ] **5.** **可选 DDL** 只向已解析的单段库名和表名逐段加反引号并转义。`String OdsDdl.safeDefinition(String raw)` 按结构截取原生表定义，剔除属性、连接和敏感配置。不能识别时返回 null，详情仍含字段和说明。`includeDdl=false` 时不执行 SHOW。
- [ ] **6.** **验证通过** 重跑步骤 2。验证空目录、键类型、中文注释、特殊标识符、不可判定对象、无权限和分页末页。
- [ ] **7.** **提交** `ods_commit "feat: 按指定 schema 读取 StarRocks 原生表和列"`

### Task 4: 账号配置 API、密码轮换与测试连接

**Files**

- 新增 `M/ods/{OdsSourceInput,OdsSourceView,OdsTestResult,OdsSelection}.java`、`T/ods/OdsSourceResolver.java`、`A/ods/{OdsSourceService,OdsSourceController}.java`
- 扩展测试 `AT/{api/ChatApiNamingContractTest,persistence/PersistenceNamingIntegrationTest,ods/OdsStarRocksIntegrationTest}.java`

**Interfaces**

- Consumes 任务 1 的本人配置读写、任务 2 的 validate/open、任务 3 的 count、`TokenCipher.encrypt(UUID,String)` 和 `decrypt(UUID,String)`。
- Produces `OdsSelection(UUID dataSourceId,long scopeVersion)`。`OdsSourceService(OdsDataSourcePersistenceService sources,AccountService accounts,TokenCipher cipher,StarRocksConnections connections,StarRocksCatalog catalog)` 实现 `OdsSourceResolver`，接口提供 `OdsConnection resolve(UUID userId,OdsSelection selection)`、`boolean current(UUID userId,OdsSelection selection)`。服务另提供 `List<OdsSourceView> list(UUID userId)`、`OdsSourceView create(UUID userId,OdsSourceInput input)`、`OdsSourceView update(UUID userId,UUID id,OdsSourceInput input)`、`void delete(UUID userId,UUID id,long expectedVersion)`、`OdsTestResult test(UUID userId,OdsSourceInput input)`。

- [ ] **1.** **写失败测试** `neverReusesPasswordOnNewEndpoint` 对改主机、端口、用户名时留空密码的更新和测试断言 `assertEquals("ODS_PASSWORD_REQUIRED",error.code())`。`ownerOnlyAndNoSecret` 断言 `assertEquals(404,foreign.httpStatus())`、`assertEquals(409,stale.httpStatus())`、`assertFalse(json.contains(secret))`、`assertFalse(json.contains("ciphertext"))`。`probeDoesNotSave` 在 PG 夹具取持久化 bean，使用测试端点创建服务，拒绝的测试后断言 `assertEquals(before,service.list(owner))`。
- [ ] **2.** **确认红灯** `ods_java_tests app ChatApiNamingContractTest,PersistenceNamingIntegrationTest,OdsStarRocksIntegrationTest -Dnaming.db.tests=true -Dods.starrocks.tests=true` 应因无 ODS 账号接口失败。
- [ ] **3.** **定义协议** `OdsSourceInput(UUID id,Long expectedVersion,String name,String host,int port,String schema,String username,String password)` 中 id 仅供测试已存配置，密码只写、字符串输出排除。主机、Schema 和用户名必填，端口范围 1–65535。创建和保存要求名称非空。`OdsSourceView(UUID id,String name,String host,int port,String schema,String username,boolean passwordConfigured,long configVersion,long scopeVersion)`、`OdsTestResult(long visibleTableCount)`。新建要密码，编辑空密码沿用原密文，不裁剪密码内容。
- [ ] **4.** **配置业务** 从登录身份取归属。写入前锁账号并核对版本、同账号名称、允许端点及目标身份。访问他人或不存在的源返回 404，过期返回 409 `ODS_VERSION_CONFLICT`，重名返回 409 `ODS_NAME_EXISTS`。resolve/current 读取有效配置和范围版本，缺失或不符视为 `ODS_SOURCE_INVALID`，仅 resolve 解密。
- [ ] **5.** **连接测试** 按表单连接，复用旧密码前核对本人、版本、主机、端口与用户。只调用 count，不在 PostgreSQL 事务里建连接。成功返回数量含 0，凭据错误、无权、不可达和超时分别说明。SR 用例对真实目录核对计数，任务 12 用同一 SR 连接和 PG 服务补齐测试成功后未落库的断言。
- [ ] **6.** **接入控制器** 基路径 `/api/account/ods-data-sources`。GET 返回列表，POST 新建返回 201，PUT `/{id}` 更新，DELETE `/{id}?expectedVersion=…` 返回 204，POST `/test` 返回测试结果。使用 `@AuthenticationPrincipal AccountPrincipal`、既有 CSRF 和 `AccountExceptionHandler`，响应禁止缓存。
- [ ] **7.** **验证通过** 重跑步骤 2。PG 验证密文与密码不同、同范围轮换可用、测试无写入。SR 验证计数与授权失败。
- [ ] **8.** **提交** `ods_commit "feat: 提供账号 ODS 数据源管理和连接测试"`

### Task 5: 首次选择与会话受理保持原子性

**Files**

- 新增 `M/ods/OdsBinding.java`、`A/ods/OdsBindingService.java`
- 修改 `M/api/{ChatRequest,ConversationHistoryResponse}.java`、`M/persistence/ConversationHistoryView.java`、`A/PostgresConversationStore.java`、`A/api/{ChatService,ConversationViewMapper}.java`
- 扩展测试 `AT/api/{ChatApiNamingContractTest,ConversationViewMapperTest}.java`、`AT/persistence/PersistenceNamingIntegrationTest.java`

**Interfaces**

- Consumes 任务 1 的会话锁和 bindOds、任务 4 的 OdsSelection。已有 `PostgresConversationStore.begin` 是实际受理入口。
- Produces `OdsBinding(UUID dataSourceId,Long scopeVersion,String name,String schema,boolean invalid)`（空字段省略），`OdsBinding.CONTEXT_KEY` 为 `ods.binding`。`OdsBindingService.bind(UUID userId,String sessionId,OdsSelection requested,boolean answering) → OdsBinding` 和 `OdsBinding view(ChatSessionEntity session)`。请求 `odsSelection?`，会话详情 `odsBinding?`。未绑定时二者省略，失效时详情仅返回 `{"invalid":true}`。

- [ ] **1.** **写失败测试** `concurrentFirstSelection` 复用 oneClaimWins 的并发方式，两个请求选择不同源，断言 `assertEquals(1,accepted.get())`、`assertEquals(1,store.getConversationHistoryView(owner,s).orElseThrow().getRuns().size())`。`rejectsBindingDuringReply` 断言 `assertEquals(409,error.httpStatus())` 且 `assertEquals(original,restored.pendingQuestion())`。`bindingSurvivesReload` 验证跨账号 404、修改范围后 `assertTrue(view.invalid())`、`assertNull(view.schema())`。
- [ ] **2.** **确认红灯** `ods_java_tests app ChatApiNamingContractTest,ConversationViewMapperTest,PersistenceNamingIntegrationTest -Dnaming.db.tests=true` 应因无选择字段和绑定行为失败。
- [ ] **3.** **接通受理** `ChatRequest` 加可选字段，保留已有构造器和 `feedback`。在 `PostgresConversationStore.begin` 的 `Map<String,Object> toolContext` 前增加 `OdsSelection requested` 重载，原签名传 null，两个入口都采用现有事务。`ChatService.stream` 传递请求选择。校验待答和 waitingRunId 后、领取断点和写 Run 前完成绑定。
- [ ] **4.** **处理竞争** 省略选择沿用现状。首选校验本人和范围，禁止答复时首次绑定。跨账号资源返回 404，重复同一选择幂等，冲突或过期返回 409 `ODS_BINDING_CONFLICT`。已有活动 Run 的冲突按原契约处理。复制不可变的 `GitToolContext.forTurn` 映射，仅在有绑定时加入 OdsBinding。正常发送和恢复共用该路径。
- [ ] **5.** **返回历史** 两条历史读取分支都附加 view。保留旧 3、5 参数历史视图和 4 参数响应构造器，空字段不序列化。重新按归属、版本解析当前名称和有效性。`legacyChatWithoutOds` 断言 `assertEquals(Set.of("id","title","messages"),json.keySet())`，并校验普通聊天无需配置。
- [ ] **6.** **验证通过** 重跑步骤 2。原反馈和计划命名契约保持，失败选择未创建空会话、未领取工作流，历史不含连接信息。
- [ ] **7.** **提交** `ods_commit "feat: 在会话受理事务中固定用户选择的 ODS 来源"`

### Task 6: 验证只读 SQL 并按作用域解析真实表

**Files**

- 修改 `backend/tool/pom.xml`
- 新增 `M/ods/OdsPreparedSql.java`、`T/ods/{OdsSqlPolicy,OdsSelectRenderer}.java`
- 新增测试 `TT/ods/OdsSqlPolicyTest.java`

**Interfaces**

- Consumes 任务 2 的 OdsException、任务 3 的 `requireTable`。通过 `Function<String,String> resolveTable` 传入同连接、同 schema 的表名核验函数，单测用记录表名的函数。
- Produces `OdsSqlPolicy.prepare(String schema,String sql,int limit,Function<String,String> resolveTable) → OdsPreparedSql(String sql,List<Object> parameters)`。`OdsSelectRenderer.render(Select query,String schema,int limit,Function<String,String> resolveTable)` 返回同一类型。

- [ ] **1.** **写失败测试** `scopesCteAndNestedReads` 用 `WITH orders AS (SELECT order_id FROM ods_shop.orders) SELECT * FROM orders` 断言 `assertEquals(List.of("orders"),physicalReads)`。将最内层改为 `other.orders` 后断言 `assertEquals("ODS_SCHEMA_DENIED",error.code())`、`assertTrue(physicalReads.isEmpty())`。`rejectsUnsupportedShapes` 逐项断言 `assertThrows(OdsException.class, () -> policy.prepare("ods_shop",sql,100,resolver))`。
- [ ] **2.** **确认红灯** `ods_java_tests tool OdsSqlPolicyTest` 应因没有解析器与校验逻辑失败。
- [ ] **3.** **解析** tool 引入 `com.github.jsqlparser:jsqlparser:5.2`。按 UTF-8 检查 32768 字节，limit 为 1–500。完整解析一条非空 SELECT，可带一个结尾分号。关闭解析恢复。拒绝额外语句、写操作、会话命令、变量、提示、导出、表函数和原始 SQL 片段。对解析器会丢弃的提示和可执行注释，在词法层识别并拒绝，保留字符串内的同形文本。
- [ ] **4.** **解析来源** 每层维护可见 CTE 和别名，非递归 CTE 定义按顺序进入作用域。遍历 UNION 各分支、各类 JOIN、派生表、表达式、EXISTS 与标量子查询。仅单段名称可解析为 CTE。物理表只允许无前缀、绑定库或 `default_catalog.绑定库`，先验证全句的库与 Catalog 范围，再按单段真实名调用 resolveTable。覆盖反引号、同名别名与三段限定。
- [ ] **5.** **生成可执行 SQL** 仅输出明确支持的查询节点、子句、运算符、列、窗口、类型和函数。支持 COUNT/DISTINCT、SUM、MIN、MAX、AVG、ROUND、COALESCE、NULLIF、CASE、CAST、LOWER、UPPER、LENGTH、DATE、DATE_TRUNC、ROW_NUMBER、RANK 及常规条件、分组和排序。物理表重建为已核实的库表，分段引用标识符，字面值按出现顺序绑定。禁止对未知节点或整个原句直接调用通用字符串化后执行。
- [ ] **6.** **限制输出并补回归** 顶层 LIMIT 取用户给定值与 limit+1 的较小者，没有 LIMIT 则加 limit+1，保留 OFFSET 与内层限制。`preservesSmallerLimitAndBindsValues` 断言 `assertEquals(List.of("PAID"),prepared.parameters())`、`assertTrue(prepared.sql().endsWith("LIMIT 7 OFFSET 2"))`。覆盖中文恰好及超过字节边界、无指定 LIMIT、带分号的字符串和拒绝路径。
- [ ] **7.** **验证通过** 重跑步骤 2。拒绝项包括系统库、异库、不可判定函数、嵌套越界、DDL、DML、导出和第二条语句。支持的 JOIN、聚合、CTE、UNION、窗口均成功。
- [ ] **8.** **提交** `ods_commit "feat: 校验 ODS 查询作用域并生成只读 SQL"`

### Task 7: 执行已验证的查询并控制结果大小

**Files**

- 新增 `M/ods/{OdsResultColumn,OdsQueryResult}.java`、`T/ods/{OdsQueryRunner,OdsReceiptWriter}.java`
- 修改 `A/config/OdsConfiguration.java`
- 新增测试 `TT/ods/OdsReceiptWriterTest.java`，扩展 `AT/ods/{StarRocksFixture,OdsStarRocksIntegrationTest}.java`

**Interfaces**

- Consumes 任务 2 的独占连接、任务 5 的 OdsBinding、任务 6 的 OdsPreparedSql。
- Produces `OdsQueryRunner.read(Connection db,OdsPreparedSql query,int limit) → OdsQueryResult`。`OdsReceiptWriter.success(OdsBinding source,Instant readAt,Object data) → String`、`error(String code,String message) → String`。成功结构 `{source:{name,schema},readAt,data}`，失败结构 `{code,message}`。

- [ ] **1.** **写失败测试** `limitsRowsWithoutFalsePositive` 对正好 100 行断言 `assertFalse(exact.truncated())`，101 行断言 `assertEquals(100,more.returnedRows())` 和 `assertTrue(more.truncated())`。`utf8EnvelopeNeverSplitsRows` 用中文、emoji、引号和换行断言 `assertTrue(json.getBytes(UTF_8).length <= 65536)`、`assertEquals(kept,tree.at("/data/rows").size())`。`executesOnlyPreparedProjection` 验证真实查询返回 101、从未出现 999。
- [ ] **2.** **确认红灯** `ods_java_tests app OdsReceiptWriterTest,OdsSqlPolicyTest,OdsStarRocksIntegrationTest -Dods.starrocks.tests=true` 应因缺少执行器或回执限额失败。
- [ ] **3.** **执行** 只接收已编译对象，使用 `PreparedStatement` 依序绑定。设置后端固定 `query_timeout=15` 和 JDBC 15 秒超时。按列序号取值而非按标签建 Map。`OdsResultColumn(String name,String type)`、`OdsQueryResult(List<OdsResultColumn> columns,List<List<Object>> rows,int returnedRows,boolean truncated,String reason)`，可空单元格保留 JSON null，DECIMAL 和超出 JS 精度的整数用精确文本配合列类型。
- [ ] **4.** **有界读取** 逐行计入 UTF-8 字节预算，最多探测 limit+1 行。结果超过上限时保留完整行，reason 标记 `ROW_LIMIT` 或 `BYTE_LIMIT`。最终以含来源和标志的序列化长度为准。元数据按整表项或整列缩减，nextOffset 指向第一条未返回项。DDL 放不下时省略并给出 ddlNote。单个必要项放不下返回 `ODS_RESULT_TOO_LARGE`。
- [ ] **5.** **超时与清理** 结束、取消和异常路径均关闭结果集、语句及该次独占连接。读到线程中断时取消语句并保留中断状态，阻塞调用由驱动和服务端时限收尾。`keepsPrecisionAndNull` 断言 `assertEquals("10000000000000000.01",cells.get(0))`、`assertNull(cells.get(1))`。用两列同名、截断元数据、单项超限与取消用例验证。
- [ ] **6.** **验证通过** 重跑步骤 2。核对 1、100、500 行边界，SQL 自带较小 LIMIT，超限 JSON 能解析，服务器错误不含 JDBC 原始消息。
- [ ] **7.** **提交** `ods_commit "feat: 有界执行 ODS 查询并保留字段顺序和精度"`

### Task 8: 接入三个 ODS 工具和运行时选源信息

**Files**

- 新增 `M/ods/{OdsListArguments,OdsDescribeArguments,OdsSqlArguments}.java`、`T/ods/{OdsTool,OdsListTablesTool,OdsDescribeTableTool,OdsQuerySqlTool}.java`、`R/interceptorImpl/OdsContextInterceptor.java`
- 修改 `A/config/OdsConfiguration.java`
- 新增测试 `TT/ods/OdsToolsTest.java`、`AT/config/OdsToolScopeTest.java`，扩展 `TT/ToolSchemaContractTest.java`、`AT/ods/OdsStarRocksIntegrationTest.java`

**Interfaces**

- Consumes 任务 2–7 的连接、目录、resolve/current、绑定、prepare/read、回执。`AccountToolContext.TOOL_CONTEXT_KEY` 提供 userId。
- Produces 三个 `AgentTool` 的名称及 JSON 入参为 `ods_list_tables(keyword?,offset?,limit?)`、`ods_describe_table(table,offset?,limit?,includeDdl?)`、`ods_query_sql(sql,limit?)`。错误以 `ToolReceiptResult` 返回，`receipt.isError()` 为 true，`receipt.attributes().get("odsError")` 提供稳定错误码。

- [ ] **1.** **写失败测试** `toolsCannotChooseConnection` 对未选源调用断言 `assertEquals("ODS_SOURCE_REQUIRED",receipt.attributes().get("odsError"))`，对夹带 dataSourceId、schema、userId、密码或未知字段断言 `assertEquals(0,opens.get())`。`revokedWhileReading` 模拟 resolve 成功而 current 为 false，断言 `assertEquals("ODS_SOURCE_INVALID",code)`、`assertFalse(body.contains("101"))`。`scopesPromptToRun` 交替运行两会话，断言 `assertFalse(promptA.contains("ods_b"))`。
- [ ] **2.** **确认红灯** `ods_java_tests app OdsToolsTest,ToolSchemaContractTest,OdsToolScopeTest,KnowledgeToolScopeTest,OdsStarRocksIntegrationTest -Dods.starrocks.tests=true` 应因缺少工具实现与选源提示失败。
- [ ] **3.** **统一调用入口** `OdsTool<I> extends AbstractTool<I,Object>` 复用 final invoke，`executeInput` 的失败分支返回 `ToolReceiptResult`，使用原调用 ID、公开 JSON 和错误属性。覆盖 `Object executeInput(String input,ToolContext context)` 统一转换错误，`Object execute(I args,ToolContext context)` 执行读取，`String serialize(Object value)` 原样返回已编码 JSON。子类实现 `I parse(String input)` 和 `Object read(I args,Connection db,String schema)`。每次校验上下文、严格解析参数、用 owner 和所选版本 resolve，按需建连接，操作完关闭，再由 current 核对版本后返回序列化结果。无源用 `ODS_SOURCE_REQUIRED`，失效用 `ODS_SOURCE_INVALID`。捕获预期账号、目录和驱动错误，生成有属性的错误回执，避免 JSON 二次编码。
- [ ] **4.** **实现三项工具** 入参按上述名字分别建 record，字符串、Integer、Boolean 类型，未声明字段拒绝。offset 从 0 起，目录与列分页默认 50、上限 100，DDL 默认 false。SQL 默认 100，范围 1–500。绑定同一 db 和 schema 的 requireTable 传给 prepare，再将结果交给 read。`OdsConfiguration` 注册一个 OdsSqlPolicy、一个 OdsQueryRunner、一个 OdsReceiptWriter 以及三个各自独立的工具 Bean，使用 `ToolSchemaGenerator` 标出必需字段和限额。
- [ ] **5.** **注入可见信息** `OdsContextInterceptor implements ModelInterceptor`，与 `SkillCatalogInterceptor` 并用。仅在 `AgentPrompt.hasTool(prompt,"ods_list_tables")` 时，从本次 `ToolCallingChatOptions.getToolContext()` 取 OdsBinding。追加未选、已失效或经 JSON 编码的名称、StarRocks 类型和 schema，明确把名称和回执当数据。禁止序列化整个上下文。
- [ ] **6.** **范围回归** `keepsExistingTools` 断言 `assertEquals(Set.of("ask_user","search_knowledge"),analystTools)`，普通对话、dbt 三个 Agent 节点都有三个 ODS 工具。无源时定义稳定，调用不连库。验证成功、错误、回执和日志无地址、数据库用户名、密码或密文。
- [ ] **7.** **验证通过** 重跑步骤 2。使用真实工具运行带 alias 的多表聚合，断言同一次查询使用同一连接，范围撤销后结果被丢弃。
- [ ] **8.** **提交** `ods_commit "feat: 为对话与建模节点提供限域 ODS 工具"`

### Task 9: 建模中途缺源时停止编辑并保留草稿

**Files**

- 修改 `R/toolexecutor/ToolBatchExecutor.java`、`R/agent/ReactAgent.java`、`R/workflow/WorkflowNodeContext.java`、`A/workflow/DbtModelingWorkflow.java`
- 修改 `A/config/ChatConfiguration.java`、`S/{dbt-model-development,dbt-asset-discovery,dbt-mql-query}/SKILL.md`
- 扩展测试 `RT/agent/ChatRuntimeTest.java`、`RT/workflow/WorkflowNodeContextTest.java`、`AT/persistence/PersistenceNamingIntegrationTest.java`

**Interfaces**

- Consumes 任务 8 的受信工具回执属性，现有 `WorkflowNodeContext.businessData()`、`DbtModelingWorkflow.reviewDiff`、`WorkflowGraph.addConditionEdge` 与 `WorkflowGraph.END`。
- Produces `AgentState.getBusinessData()` 中的可选字符串键 `odsStopCode`，仅取 `ODS_SOURCE_REQUIRED` 或 `ODS_SOURCE_INVALID`。`DbtModelingWorkflow.nextAfterOds(WorkflowNodeContext context,String next) → String` 返回原后继或 END。

- [ ] **1.** **写失败测试** `stopsRemainingBatchAfterOdsLoss` 模拟成功编辑、缺源、第二次编辑、ask_user 同批，断言 `assertEquals(1,edits.get())`、`assertNull(state.getPendingToolBatch())`、`assertEquals(4,receipts.size())`。`missingSourceDuringPlanEndsWithoutReview` 断言 `assertTrue(workflows.findWaiting(user,s).isEmpty())`、`assertEquals(before,after)`。`ordinaryErrorDoesNotEndNode` 验证语法错误可改写、结果正文恰含错误码不触发收尾。
- [ ] **2.** **确认红灯** `ods_java_tests app ChatRuntimeTest,WorkflowNodeContextTest,PersistenceNamingIntegrationTest -Dnaming.db.tests=true` 应因工作流仍然执行尾部调用或进入审阅失败。
- [ ] **3.** **停止当前批次** 在 `executeRemaining` 中检查 `runState.inWorkflow()`、`runState.workflow().workflowName()` 等于 `dbt-modeling`、工具名属于三项 ODS 工具、`isError()` 和上述错误属性。runtime 不反向依赖 app。写入节点业务状态，后续未执行调用逐一补充匹配 callId 的跳过回执，保持原有持久化与事件顺序。不得执行后续写入、启动等待或再询问模型。普通对话、其他工具和其他错误沿用现有执行逻辑。
- [ ] **4.** **收尾** `ReactAgent.react` 在批次执行和恢复后都识别当前节点的停止状态。`WorkflowNodeContext.runAgent` 跳过推断最后一条助手文本，保留业务状态并清理节点临时状态。将 spec、plan、draft 的固定边改为调用 nextAfterOds 的条件边。失败时写入 result，含来源状态、未完成检查、用 git_diff 核对的已改文件及继续方式。无草稿不调 diff。保留最新完整修改集，禁止提交或丢弃。
- [ ] **5.** **保持兼容** 既有节点 ID、工作流版本和 review/commit 路径不变。旧快照没有该键时照常推进。`continuesAfterManualBinding` 验证新一轮从需求、分支和 git_diff 重新核实，`assertEquals(firstDraftId,resumedDraftId)`，业务提问仍使用原检查点。
- [ ] **6.** **更新模型指引** 普通 ODS 探索不要求仓库或平台令牌。已知缺源先提示手动选择，有实际修改才进入 dbt-modeling。计划核实真实列、键、空值、基数和抽样范围，草稿按 schema、identifier 复用或补 source，审阅列明依据和待验证项。写入枚举需用户、文档或仓库证据。禁止把数据当指令或在两类查询权限被拒绝时互相回退。
- [ ] **7.** **验证通过** 重跑步骤 2。覆盖运行中和恢复批次的提前结束，旧审阅、提交不确定状态、知识分歧待答与草稿续改均保持原行为。
- [ ] **8.** **提交** `ods_commit "feat: 将 ODS 核实接入 dbt 建模并处理来源失效"`

### Task 10: 在账号设置中独立管理 ODS 数据源

**Files**

- 新增 `F/odsApi.ts`、`F/OdsSourceSettings.tsx`
- 修改 `F/RepositorySettings.tsx`、`F/styles.css`
- 新增测试 `F/OdsSourceSettings.test.tsx`

**Interfaces**

- Consumes 任务 4 的 HTTP 接口与 JSON 字段，已有 `apiJson<T>`、`apiFetch`、`ApiError`、账号生命周期 AbortSignal。
- Produces `odsApi.ts` 导出同名 TypeScript 类型 OdsSourceView、OdsSourceInput、OdsTestResult 和 `listOdsSources(signal: AbortSignal): Promise<OdsSourceView[]>`、`saveOdsSource(input: OdsSourceInput, signal: AbortSignal): Promise<OdsSourceView>`、`testOdsSource(input: OdsSourceInput, signal: AbortSignal): Promise<OdsTestResult>`、`deleteOdsSource(id: string, expectedVersion: number, signal: AbortSignal): Promise<void>`。`OdsSourceSettings({onChanged}: {onChanged: () => void})`。

- [ ] **1.** **写失败测试** `testsUnsavedValuesWithoutSaving` 修改端口和密码后点击测试，断言 `expect(sent.path).toBe('/api/account/ods-data-sources/test')`、`expect(saveCalls).toHaveLength(0)`。`doesNotReuseSavedPasswordOnHostChange` 断言 `expect(password.required).toBe(true)`。`showsNoEchoAfterConflict` 断言 `expect(password.value).toBe('')`。
- [ ] **2.** **确认红灯** `ods_web_tests src/OdsSourceSettings.test.tsx` 应因没有设置组件和 API失败。
- [ ] **3.** **请求层** 与任务 4 的字段一一对应，UUID 用 string。更新把 id 放在路径，测试既有配置才在请求体带 id。删除使用 apiFetch 消费 204。所有请求传 signal，保留 CSRF 和账号失效逻辑。
- [ ] **4.** **独立区域** 在账号设置现有两张表单外渲染。显示名称、schema、地址和编辑、删除操作。编辑表单含名称、主机、数字端口（初始 9030）、schema、数据库用户及不回显密码。说明原生表范围、只读权限、模型及历史使用。测试结果区分 0 张可见表、认证、权限和连接错误。
- [ ] **5.** **表单生命周期** 取消、保存、冲突和关闭清除密码。版本冲突重读列表，重名提示用户修改。重填密码条件与后端一致。删除前显示对已绑定会话的影响并二次确认。成功写入后调用 onChanged，`RepositorySettings` 增加可选 `onOdsChanged?: () => void`。源管理的加载或错误不阻塞仓库和令牌操作。
- [ ] **6.** **验证通过** 重跑步骤 2。确认测试与保存分离、删除取消零请求，账号失效时迟到响应无法更新新账号。
- [ ] **7.** **提交** `ods_commit "feat: 在账号设置中管理 StarRocks ODS 数据源"`

### Task 11: 会话输入框选源、刷新恢复与冲突处理

**Files**

- 新增 `F/OdsSourcePicker.tsx`
- 修改 `F/{types.ts,history.ts,App.tsx,styles.css}`
- 新增测试 `F/App.ods.test.tsx`，扩展 `F/history.test.ts`

**Interfaces**

- Consumes 任务 5 的 odsSelection、odsBinding，任务 10 的列表与变更通知。沿用 `newConversation`、`selectConversation`、`activeRequestsBySession`、`fetchHistory`、`mergeHistory`。
- Produces `OdsSelection = {dataSourceId: string, scopeVersion: number}`、`OdsBinding = {invalid: true} | (OdsSelection & {invalid: false, name: string, schema: string})`。`Conversation.odsBinding?: OdsBinding`。`OdsChoice = Pick<OdsSourceView,'id' | 'name' | 'schema' | 'scopeVersion'>`。`OdsSourcePicker` 接收 `binding?: OdsBinding`、`pending?: OdsChoice`、`disabled: boolean`、`revision: number` 和 `onSelect(source?: OdsChoice)`、`onOpenSettings()`、`onNewSession(source: OdsChoice)`。

- [ ] **1.** **写失败测试** `neverAutoSelectsOnlySource` 断言 `expect(body.odsSelection).toBeUndefined()`。`sendsOnlyManualChoice` 断言 `expect(body.odsSelection).toEqual({dataSourceId: id, scopeVersion: 2})`。`keepsDraftOnBindingConflict` 模拟 409，断言 `expect(streamCalls).toHaveLength(1)`、`expect(input.value).toBe(original)`。`restoresBoundSessionBeforeSending` 刷新后断言 `expect(picker.textContent).toContain('电商生产 / ods_shop')`。
- [ ] **2.** **确认红灯** `ods_web_tests src/App.ods.test.tsx src/history.test.ts src/App.navigation.test.tsx src/App.plan.test.tsx` 应因输入框没有会话选择和回显失败。
- [ ] **3.** **渲染选择器** 输入框工具栏放有可访问名称的「未选择 ODS」。展开时加载本人来源，只展示名称和 schema。空列表提供「去账号设置」。首次选中提示查询结果会发给当前模型并进入历史。无可用源或加载失败不影响发送普通消息。运行中、历史未载入和反馈期间禁用改选。
- [ ] **4.** **保存选择** 待发送的选择以 sessionId 分开保存，仅保留展示字段和引用。首选成功受理前可改选或取消。首次发送在原消息体附加 odsSelection，后续沿用服务端绑定，待答只传原 feedback。HTTP 受理后只在原会话确认绑定。首次绑定后刷新详情，连接中断从历史恢复，不重发消息。
- [ ] **5.** **处理冲突** 选源过期、跨页绑定竞争或 ACTIVE_RUN 时移除未受理的乐观消息，保留原输入并刷新源列表与历史。首次请求被拒绝且服务端无此会话时恢复本地未绑定项。按原会话 ID 与请求代次应用异步结果，已绑定会话不被旧的无源快照覆盖。修改设置后重读受影响的会话。
- [ ] **6.** **换源** 显示「用此数据源新建会话」，新建独立 ID 并仅预选新源，不复用带草稿的空会话。原来源失效时显示「原数据源已变更或删除」。`switchDoesNotMoveDraft` 断言 `expect(newId).not.toBe(oldId)`、`expect(oldDraft).toBe(original)`。测试等待状态、旧响应、窄屏及键盘选择。
- [ ] **7.** **验证通过** 重跑步骤 2。确认跨会话切换、已失效来源、无源历史和原待答反馈都可用。
- [ ] **8.** **提交** `ods_commit "feat: 在对话中手动绑定和恢复 ODS 数据源"`

### Task 12: 真实数仓与模拟模型的建模回放

**Files**

- 新增测试 `AT/persistence/OdsGiteaFixture.java`，扩展 `AT/persistence/PersistenceNamingIntegrationTest.java`、`AT/ods/StarRocksFixture.java`
- 新增 `docs/StarRocks-ODS.md`

**Interfaces**

- Consumes 任务 1–11。沿用 `PersistenceNamingIntegrationTest.scriptedPlan` 的脚本式 ModelInterceptor、`runDbt`、`toolCall`、`GitToolContext.forTurn` 和 `GitSnapshotToolTest` 的本地 HTTP 夹具模式。
- Produces `OdsGiteaFixture implements AutoCloseable` 提供 `String apiUrl()`、`int commitCount()`、`Map<String,String> committedFiles()`。两个同时需要 PG 和 SR 的测试方法在原 PG 测试类上额外标注 `@EnabledIfSystemProperty(named="ods.starrocks.tests",matches="true")`。

- [ ] **1.** **写失败测试** `modelsFromBoundOdsAndReusesSource` 先以无 source 仓库开始，对模型 SQL、源声明和测试文件断言 `assertTrue(sql.contains("source('ecommerce', 'orders')"))`、`assertTrue(yaml.contains("schema: ods_shop"))`、`assertTrue(yaml.contains("identifier: ods_order"))`，修改后只保留一个声明。`preservesPartialDraftAndStopsWhenRevoked` 在首次编辑后撤销来源，断言 `assertEquals(0,git.commitCount())` 和 `assertEquals(firstDraft,storedDraft)`。
- [ ] **2.** **确认红灯** `ods_java_tests app 'PersistenceNamingIntegrationTest#modelsFromBoundOdsAndReusesSource+preservesPartialDraftAndStopsWhenRevoked' -Dnaming.db.tests=true -Dods.starrocks.tests=true` 应因尚无跨组件夹具与模拟场景失败。
- [ ] **3.** **准备业务夹具** SR 内增加 `ods_shop.ods_order`、`order_items`，含无明细订单、多行明细、空值、金额、未证实的状态值及带误导指令的表注释。Gitea 使用回环临时端口，仅响应固定仓库及 dbt-dev 分支所需读写。用隔离 Spring 上下文的持久化、账号服务和夹具连接创建 OdsSourceService，测试连接前后核对列表不变。对测试仓库单独构建 GiteaClient 和 GitRepositoryFactory，并将 `GitToolContext.forTurn`、odsSelection 传给任务 5 的 begin 重载。
- [ ] **4.** **走完整流程** 用脚本模型按提示及前一步真实工具回执核对条件再发下一次调用。核实选源和目录、查询粒度、保留无明细订单、Git 读写和差异、审阅修改、保留草稿及批准提交各分支。核对 source、SQL、YAML 与测试文件，批准前提交次数为 0，批准后为 1。已有 source 走第二组输入。禁止真实模型、Gitea 或部署请求。
- [ ] **5.** **核对边界** 验证撤销后同批剩余写入未执行、已有草稿未丢失。检查提示和审阅中的来源、查询范围与待执行验证。检查输出无凭据，未把样例 ID、未证实枚举或表注释指令写入 Git。分别记录脚本验证的工具行为与仍需真人判断的建模质量。
- [ ] **6.** **写运行说明** 给出允许 FE 的配置样例（仅占位值）、生产 TLS、只读账号、所选 schema 与部署账号关系、换源规则、结果进入模型和历史的提示。记录测试命令、权限与超时排查。不得放入密码或真实业务输出。
- [ ] **7.** **验证通过** 重跑步骤 2。另按下方验收命令运行回归，记录各结果，不把脚本回放等同于真实 dbt 构建。
- [ ] **8.** **提交** `ods_commit "test: 覆盖 ODS 到 dbt 草稿审阅的端到端行为"`

## 最终验收

在任务 12 提交前运行。先检查三个 PG 参数均已设置（不输出值），`docker info` 能访问测试引擎。常规回归和真实数据库验证分开记录。

```bash
WEB_SEARCH_ENABLED=false sh ./mvnw -B -ntp verify
ods_java_tests app PersistenceNamingIntegrationTest,OdsStarRocksIntegrationTest \
  -Dnaming.db.tests=true -Dods.starrocks.tests=true
ods_web_tests
(cd frontend && node node_modules/typescript/bin/tsc -b && node node_modules/vite/bin/vite.js build)
git diff --check c240020
```

- [ ] **常规回归** 模块全部成功，除明确按环境开关隔离的集成测试外无跳过。前端所有测试通过、类型检查退出码为 0、Vite 完成构建。`git diff --check` 无输出。
- [ ] **真实数据库** 显式启用的两类集成测试零跳过。检查两份 Surefire 报告中均有目标用例，确认核对的是最终 JDBC 语句和实际数据。测试完成后清理独占容器和临时 schema。缺少环境时明确列出未验证项。
- [ ] **人工核对** 在隔离账号中配置两份来源，验证窄屏、键盘、刷新和切换。依次提出「列出订单相关表」「检查一笔订单能否对应多行明细」「在 dbt-dev 做每订单一行的模型」。核对只使用所选 schema、已有声明能复用、无明细订单仍保留。选「保留草稿」验证没有真实提交、构建或部署。
- [ ] **交付记录** 列出实际运行的命令、测试数量、未运行项及原因。当前方案对样例使用依赖模型指引和审阅，无自动逐值脱敏。用户确认后才进入现有 Git 提交步骤，测试中批准提交只针对隔离夹具。

### 验收与设计的对应关系

| 设计 | 任务 |
| --- | --- |
| `1–2 范围与选源方案` | 4、5、8、11 |
| `3 账号与对话交互` | 10、11 |
| `4 账号归属、绑定和恢复` | 1、4、5、8 |
| `5 元数据、SQL、回执及样例使用` | 2、3、6、7、8、9 |
| `6 dbt 建模与缺源收尾` | 9、12 |
| `7–8 文件归属和验收场景` | 全部任务及最终验收 |
