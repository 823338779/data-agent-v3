# 多账号运行说明

## 登录与仓库设置

启动后通过页面注册或登录。登录账号独立拥有会话、运行记录、历史消息、检查点、Git 草稿和长期记忆；服务端从已认证的会话取得 userId，不接受客户端或模型选择其他账号。

在侧栏的仓库设置中填写 metric_store 的 `owner/repo` 或当前 Gitea 实例的仓库 URL，以及该仓库的 Gitea token。保存后不回显 token，Git 工具通过本轮 ToolContext 获取账号配置。保存设置不代表远端鉴权成功；实际访问时由 Gitea 检查权限。多个账号可以绑定同一仓库，各自使用独立凭据。

同账号有运行中的任务时不能保存配置。存在未提交草稿或提交结果待确认的修改集时不能更换仓库，但可以更新同一仓库的 token。提交结果待确认的修改集不能删除，需回到会话核对远端结果。配置版本过期时需刷新再保存。

## 服务端配置

应用读取项目根目录的 `.env`（已被 Git 忽略），也支持环境变量：

| 配置 | 用途 |
| --- | --- |
| `ACCOUNT_TOKEN_ENCRYPTION_KEY` | Base64 编码的 32 字节随机密钥，用于 AES-256-GCM 加密账号 token。需持久保存并单独备份。 |
| `BOOTSTRAP_ADMIN_PASSWORD_HASH` | 首次执行 V13 迁移时用于初始化 admin 的 BCrypt 哈希。不要填写明文密码。后续启动不重置密码。 |
| `CHAT_GITEA_API_URL` | 统一的 Gitea 实例 API 地址，以 `/api/v1` 结尾。 |
| `SESSION_COOKIE_SECURE` | HTTPS 部署时设为 `true`；本地 HTTP 默认为 `false`。 |

原全局 `CHAT_GITEA_TOKEN` 不再用于账号鉴权。加密主密钥丢失或改变后，既有 token 将无法解密，需要账号重新配置 token；普通聊天仍可使用。

## 首次升级

1. 确认没有进行中的运行，对 PostgreSQL 做完整备份，并保存升级前数据计数。
2. 配置初始 admin 密码哈希及加密主密钥；不要将它们提交到仓库。
3. 启动应用，Flyway V13 在事务中创建账号表，将十张业务表的存量数据归入 admin，并建立包含 userId 的归属约束。
4. 如未完成修改集涉及多个仓库，迁移会中止，需先明确处理这些草稿。只有一个仓库时自动保留该仓库绑定，token 仍需在页面配置。
5. 验证 admin 登录、升级前后数据计数及归属，再检查历史会话和仓库设置。

admin 是存量数据的初始拥有者，不具有绕过其他账号隔离的权限。Flyway 自身的迁移元数据属于系统表，不归业务用户所有。

## 验证命令

```powershell
mvn -q -pl backend/app -am test '-Dtest=*Test,*IT' '-Dsurefire.failIfNoSpecifiedTests=false'
cd frontend
npm test
npm run build
```

后端集成测试使用独立的 Testcontainers PostgreSQL，覆盖存量迁移、账号隔离、配置锁竞争和凭据处理；Git 工具测试使用本地模拟 Gitea，不向真实仓库写入。
