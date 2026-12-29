# 从 StarRocks ODS 开发 dbt 模型

## 在账号中配置数据源

所有 ODS 连接信息都由用户在「账号设置 → 上游数据源」中填写。保存后即可使用，无需配置服务启动参数或重启服务。未配置数据源时仍可普通聊天。

- 填写 StarRocks FE 的单个 DNS 名称或 IPv4 地址和 MySQL 协议端口（默认 9030），主机不能包含 URL 或连接选项。业务 schema 使用 1 至 64 个英文字母、数字、下划线或连字符，首字符不能是连字符。
- 测试连接和实际查询均使用明文连接。Agent 到 StarRocks 之间的 SQL 和查询结果不经 TLS 加密。请使用可信网络并限制出站访问范围。
- 在 `application.properties` 中为 `app.account.token-encryption-key` 配置独立的密钥，使用 Base64 编码的 32 字节随机值，不能依赖仓库中的开发默认值。ODS 与原有 Git、平台令牌共用 `TokenCipher`。已有实例更换此密钥前需要安排凭据迁移，否则原密文无法解密。可在账号设置中单独轮换数据库密码。
- 登录账号决定可以选择哪些连接。Schema 是连接的默认库。工具直接执行 SQL，数据库账号决定可访问的库、表和可执行的操作。拥有写权限时，助手可以直接修改数据、建表和删表。仅用于查询时建议配置只读账号。
- 同一数仓的 dbt 部署账号由指标平台环境管理。该账号需要能读取所用 ODS 表，并能在目标 schema 中建模。无需在 Agent 中填写部署账号、部署目标或环境。ODS 连接测试不能验证部署权限。

## 使用流程

1. 打开「账号设置」中的「上游数据源」。填写名称、主机、端口、Schema 和数据库用户名。数据库账号没有密码时，直接留空即可。「测试连接」使用当前表单，执行 `SHOW TABLES` 统计默认库可见的表和视图。测试不会保存。保存后才能选用。
2. 展开输入框的「未选择上游数据源」，核对名称和 schema。第一次携带选择发送消息后，会话固定此来源。也可以在已有的未绑定会话中首次选择。待答期间不能变更。换源请选择「用此数据源新建会话」。
3. 可先问「列出订单相关表」「检查一笔订单能否对应多行明细」。普通探查不需要绑定仓库或指标平台令牌。查询结果、字段和注释会进入当前模型、会话历史及可能生成的摘要。优先使用聚合，敏感列应在数仓端限制访问。
4. 需要修改仓库时先配置 Git，再明确分支和需求，例如「在 dbt-dev 建一个每笔订单一行的模型，保留无明细订单」。核对已有 source 的 schema 和 identifier、关联粒度、空值处理和验证范围。审阅中可要求修改、保留草稿或批准提交。Agent 不会执行 dbt 构建或部署。
5. 模型指引禁止将真实样例用于代码、长期记忆、外部搜索或沙箱。系统没有对模型输出逐值自动脱敏。提交前仍要检查 SQL、YAML、测试、注释和样例。

主机、端口和用户名不变时，密码留空会保留原密码。要清除已保存的密码，请勾选「使用空密码」再保存。改名或更改密码会保留会话绑定。变更主机、端口或用户名后，留空将使用空密码，不会沿用原密码。修改上述连接身份、变更 schema 或删除配置会使旧绑定失效，历史和草稿保留。若本轮查询期间撤销来源，结果会在返回前丢弃。未绑定时先在输入框选源再发送「继续」。来源已失效时请新建会话。建模节点收到对应错误时会停止本轮建模，同时跳过外层对话已安排的后续操作，保留已写入的修改。

## 直接执行 SQL

`ods_query` 只接收 `sql` 字符串。当前用户和会话绑定通过 `ToolContext` 传入，业务服务按用户配置打开连接。模型只收到连接是否可用的提示。系统不向提示词或回执附加数据源名、默认库名或连接凭据。SQL 主动查询的内容会原样返回，例如 `SELECT DATABASE()` 会返回当前库名。

```json
{"sql":"SELECT YEAR(biz_date), WEEK(biz_date, 3) FROM ods_orders LIMIT 10"}
```

每次调用使用新连接。需要共享会话状态时，把多条语句用分号分隔放在同一次调用中。单条查询的 `data` 有 `columns`、`rows` 和 `returnedRows`，无结果集的语句返回 `data.affectedRows`。多组结果按执行顺序组成 `data` 数组。用 `SHOW TABLES` 列出表名，用 `DESC 表名` 查看列，用 `SHOW CREATE TABLE 表名` 核实建表定义。

**写操作直接作用于上游数据库，不经过 Git 草稿审阅。** 多条语句中的后续语句失败、连接中断或数据源被撤销时，已生效的写入不会随工具报错自动回滚。重试前先核对数据库状态。

## 排查

| 现象 | 建议 |
| --- | --- |
| 连接失败 | 核对账号中填写的主机、端口、数据库名称和凭据，检查网络及数据库是否允许明文连接。连接超时为 5 秒 |
| 认证失败、无权限、可见表数为 0 | 检查密码、默认库名称和目标对象的操作权限。连接成功只说明可以访问默认库，写入权限由数据库在执行时检查 |
| `ODS_QUERY_FAILED` | 查看错误码和修正建议。例如字段歧义时用表别名限定字段，字段不存在时先用 `DESC` 核对。未知错误保留通用提示。工具不会自动重放 SQL |
| 结果过大或超时 | 工具不追加行数限制、不截断回执，也不覆盖数据库的执行超时。大量结果会占用服务内存和模型上下文。可聚合、缩小查询范围，或在 SQL 中写 `LIMIT` 和 `OFFSET` |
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
