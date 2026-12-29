# 从 StarRocks ODS 开发 dbt 模型

## 在账号中配置数据源

所有 ODS 连接信息都由用户在「账号设置 → ODS 数据源」中填写。保存后即可使用，无需配置服务启动参数或重启服务。未配置数据源时仍可普通聊天。

- 填写 StarRocks FE 的单个 DNS 名称或 IPv4 地址和 MySQL 协议端口（默认 9030），主机不能包含 URL 或连接选项。业务 schema 使用 1 至 64 个英文字母、数字、下划线或连字符，首字符不能是连字符。
- 测试连接和实际查询均使用明文连接。Agent 到 StarRocks 之间的 SQL 和查询结果不经 TLS 加密。请使用可信网络并限制出站访问范围。
- 通过部署密钥管理配置独立的 `ACCOUNT_TOKEN_ENCRYPTION_KEY`，使用 Base64 编码的 32 字节随机值，不能依赖仓库中的开发默认值。ODS 与原有 Git、平台令牌共用 `TokenCipher`。已有实例更换此密钥前需要安排凭据迁移，否则原密文无法解密。可在账号设置中单独轮换数据库密码。
- 使用只读账号，仅授予指定库必要原生表的 SELECT 权限，不授予写入、创建对象、外部资源或自定义函数权限。登录账号决定可以选择哪些配置。数仓账号决定可见表的范围。即使数仓账号可以读多个库，Agent 也只允许访问配置中的一个库。
- 同一数仓的 dbt 部署账号由指标平台环境管理。该账号需要能读取所用 ODS 表，并能在目标 schema 中建模。无需在 Agent 中填写部署账号、部署目标或环境。ODS 连接测试不能验证部署权限。

## 使用流程

1. 打开「账号设置」中的「ODS 数据源」。填写名称、主机、端口、Schema 和数据库用户名。数据库账号没有密码时，直接留空即可。「测试连接」使用当前表单，仅统计所选库可见的原生表。测试不会保存。保存后才能选用。
2. 展开输入框的「未选择 ODS」，核对名称和 schema。第一次携带选择发送消息后，会话固定此来源。也可以在已有的未绑定会话中首次选择。待答期间不能变更。换源请选择「用此数据源新建会话」。
3. 可先问「列出订单相关表」「检查一笔订单能否对应多行明细」。普通探查不需要绑定仓库或指标平台令牌。有限的查询结果、字段和注释会进入当前模型、会话历史及可能生成的摘要。优先使用聚合，敏感列应在数仓端限制访问。
4. 需要修改仓库时先配置 Git，再明确分支和需求，例如「在 dbt-dev 建一个每笔订单一行的模型，保留无明细订单」。核对已有 source 的 schema 和 identifier、关联粒度、空值处理和验证范围。审阅中可要求修改、保留草稿或批准提交。Agent 不会执行 dbt 构建或部署。
5. 模型指引禁止将真实样例用于代码、长期记忆、外部搜索或沙箱。系统没有对模型输出逐值自动脱敏。提交前仍要检查 SQL、YAML、测试、注释和样例。

主机、端口和用户名不变时，密码留空会保留原密码。要清除已保存的密码，请勾选「使用空密码」再保存。改名或更改密码会保留会话绑定。变更主机、端口或用户名后，留空将使用空密码，不会沿用原密码。修改上述连接身份、变更 schema 或删除配置会使旧绑定失效，历史和草稿保留。若本轮查询期间撤销来源，结果会在返回前丢弃。未绑定时先在输入框选源再发送「继续」。来源已失效时请新建会话。建模节点收到对应错误时会停止本轮建模，同时跳过外层对话已安排的后续操作，保留已写入的修改。

## 读取范围和排查

| 现象 | 建议 |
| --- | --- |
| 连接失败 | 核对账号中填写的主机、端口、数据库名称和凭据，检查网络及数据库是否允许明文连接。连接超时为 5 秒 |
| 认证失败、无权限、可见表数为 0 | 分别检查密码、库表 SELECT 授权、当前库是否有可见的原生表。只支持 default_catalog 的原生 OLAP 表，排除系统库、视图、物化视图、外表。字段和键以 [StarRocks 目录](https://docs.starrocks.io/docs/sql-reference/information_schema/tables_config/) 为准 |
| 单条查询被拒绝 | 通过 `ods_query` 使用 `SHOW TABLES [LIKE '模式']`、`DESC 表名` 或单条只读 `SELECT`（支持非递归 CTE、子查询、JOIN、UNION、常见聚合或窗口函数）。禁止跨库、注释、会话命令、写入及未放行的函数。不要通过已发布资产的查询工具绕过拒绝 |
| `ODS_QUERY_FAILED` | 对可识别的 StarRocks SQL 错误，工具会返回错误原因和修正建议，模型可修改 SQL 后重试。例如字段歧义时用表别名限定字段，字段不存在时先用 `DESC` 核对。行列位置对应实际执行的 SQL，可能与输入文本不同。回执只保留已核对的标识符、受限的类型和位置信息，未知错误保留通用提示。工具不会自动重放失败的 SQL |
| 结果截断或超时 | 默认最多返回 100 项，上限 500 项；`SHOW TABLES` 与 `DESC` 可按 `nextOffset` 传入 `offset` 翻页。SQL 最多 32 KiB，回执最多 64 KiB。缩小投影、分区和时间范围，优先聚合。查询时限为 15 秒，行数上限不能控制扫描量 |
| 返回配置冲突 | 刷新后重新核对配置或会话。不会自动重发提问 |

## 验证

从仓库根目录执行。集成测试需 Docker、StarRocks 测试镜像、独立的 PostgreSQL 17 测试库及创建和删除测试 schema 的权限。在本地安全注入 `NAMING_TEST_JDBC_URL`、`NAMING_TEST_DB_USER`、`NAMING_TEST_DB_PASSWORD`。禁止使用业务实例。

```sh
WEB_SEARCH_ENABLED=false sh ./mvnw -B -ntp verify
WEB_SEARCH_ENABLED=false sh ./mvnw -B -ntp -pl :app -am \
  -Dtest=PersistenceNamingIntegrationTest,OdsStarRocksIntegrationTest \
  -Dsurefire.failIfNoSpecifiedTests=false -Dnaming.db.tests=true -Dods.starrocks.tests=true test
(cd frontend && node node_modules/vitest/vitest.mjs run && node node_modules/typescript/bin/tsc -b && node node_modules/vite/bin/vite.js build)
```

回放使用临时 StarRocks 3.5.19、隔离的 PostgreSQL schema、脚本模型及回环 HTTP Git 服务，覆盖已有或缺少 source、审阅修改、保留草稿、批准后提交和中途撤销。脚本只验证工具和工作流行为。模型能否准确理解真实业务口径、部署账号权限与实际 dbt 测试结果需在相应环境独立验证。
