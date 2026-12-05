# 多账号运行说明

## 登录与仓库设置

启动后通过页面注册或登录。登录账号独立拥有会话、运行记录、历史消息、检查点、Git 草稿和长期记忆；服务端从已认证的会话取得 userId，不接受客户端或模型选择其他账号。

在侧栏的仓库设置中填写 metric_store 的 `owner/repo` 或当前 Gitea 实例的仓库 URL，以及该仓库的 Gitea token。保存后不回显 token，Git 工具通过本轮 ToolContext 获取账号配置。保存设置不代表远端鉴权成功；实际访问时由 Gitea 检查权限。多个账号可以绑定同一仓库，各自使用独立凭据。

同账号有运行中的任务时不能保存配置。存在未提交草稿或提交结果待确认的修改集时不能更换仓库，但可以更新同一仓库的 token。提交结果待确认的修改集不能删除，需回到会话核对远端结果。配置版本过期时需刷新再保存。

## PostgreSQL 数据库

账号、仓库配置、会话、检查点、记忆和 Git 草稿统一保存在 PostgreSQL。`AccountService` 通过 MyBatis-Plus 访问同一个数据源，账号行锁和配置变更在同一数据库事务中执行。

默认连接为 `jdbc:postgresql://127.0.0.1:5432/runtime_impl`，数据库用户为 `runtime_impl`。连接配置位于 `application.properties` 的 `spring.datasource.*`，可通过环境变量 `CHAT_DB_URL`、`CHAT_DB_USER` 和 `CHAT_DB_PASSWORD` 覆盖。Flyway 使用 `classpath:db/migration` 的 PostgreSQL 迁移脚本。

旧的 `data/runtime.mv.db` 文件保留，但正式应用不会读取它，也不会自动将其中的数据导入 PostgreSQL。若 H2 中有需要保留的新增数据，应单独核对并迁移，不能将切换连接地址当作数据迁移。H2 驱动仅用于旧 H2 初始化脚本的测试，不包含在正式运行依赖中。

## 服务端配置

模型、数据库、账号、Gitea、Agent、技能目录和 HTTP 会话的配置集中在 [application.properties](../backend/app/src/main/resources/application.properties)。文件中的默认值随 JAR 打包，部署时可通过对应环境变量覆盖。

对话和摘要共用 `app.chat.providers.openrouter.model` 指定的模型。项目根目录的 `.env` 只保存两者共用的 `OPENROUTER_API_KEY`，已被 Git 忽略。首次配置时复制 [.env.example](../.env.example) 为 `.env` 并填写密钥。服务启动时从工作目录读取该文件。也可以直接设置同名环境变量。

| 配置 | 用途 |
| --- | --- |
| `ACCOUNT_TOKEN_ENCRYPTION_KEY` | Base64 编码的 32 字节随机密钥，用于 AES-256-GCM 加密账号 token。需持久保存并单独备份。 |
| `BOOTSTRAP_ADMIN_PASSWORD_HASH` | 首次执行 V13 时用于初始化 admin 的 BCrypt 哈希。后续启动不重置已有账号密码。 |
| `CHAT_GITEA_API_URL` | 统一的 Gitea 实例 API 地址，以 `/api/v1` 结尾。 |
| `SESSION_COOKIE_SECURE` | HTTPS 部署时设为 `true`；本地 HTTP 默认为 `false`。 |

原全局 `CHAT_GITEA_TOKEN` 不再用于账号鉴权。加密主密钥丢失或改变后，既有 token 将无法解密，需要账号重新配置 token；普通聊天仍可使用。

## PostgreSQL 的 V13 升级

1. 确认没有进行中的运行，对 PostgreSQL 做完整备份，并保存升级前数据计数。
2. 核对初始 admin 密码哈希及加密主密钥。已有账号 token 的部署需沿用原加密主密钥。
3. 启动应用，Flyway V13 在事务中创建账号表，将十张业务表的存量数据归入 admin，并建立包含 userId 的归属约束。
4. 如未完成修改集涉及多个仓库，迁移会中止，需先明确处理这些草稿。只有一个仓库时自动保留该仓库绑定，token 仍需在页面配置。
5. 验证 admin 登录、升级前后数据计数及归属，再检查历史会话和仓库设置。

admin 是存量数据的初始拥有者，不具有绕过其他账号隔离的权限。Flyway 自身的迁移元数据属于系统表，不归业务用户所有。

## PostgreSQL 的 V14 升级

V14 删除未使用的 `ai_session_index` 表及其索引、约束和表内数据。当前账号隔离和会话查询均直接使用业务表的 `user_id`，不依赖该表。会话、消息、草稿和长期记忆保持不变。

保留已执行的 V3、V13 脚本及其历史测试，避免破坏 Flyway 校验。新建数据库完整执行迁移后也不会保留该表。

## 验证命令

```powershell
mvn -q -pl backend/app -am test '-Dtest=*Test,*IT' '-Dsurefire.failIfNoSpecifiedTests=false'
cd frontend
npm test
npm run build
```

账号服务、应用重启、会话、记忆、草稿、隔离和迁移测试使用独立的 Testcontainers PostgreSQL，验证真实 PostgreSQL 的 SQL 与锁行为。旧 H2 初始化脚本仅保留单独的兼容性回归测试。
