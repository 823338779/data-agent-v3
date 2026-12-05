# 多账号实现计划

**Goal:** 实现注册登录、每账号仓库与凭据、全部 PostgreSQL 业务数据隔离，并初始化 admin 和迁移存量数据。
**Architecture:** Spring Security HttpSession；显式 UUID userId；用户绑定 Saver；ToolContext 携带只读 AccountToolContext；复合外键保证父子归属。
**Tech Stack:** 当前 Java/Spring/MyBatis/PostgreSQL/React 技术栈。
**Spec:** ../specs/2026-12-05-multi-account-design.md（用户已批准）。

使用 writing-plans、subagent-driven-development 与 dispatching-parallel-agents；按文件所有权并行实现独立模块，主代理负责集成与整体验证。所有工作留在当前 runtime-impl 分支，保留已有 ReactAgent 最大轮次及 application.properties 改动；不自动提交或推送。用户已要求直接实施，不重复请求审批。

## 接口约定

- userId 在 Java 使用 UUID，数据库 uuid。
- PostgresSaver 不再作为无用户 Saver 暴露；forUser(UUID) 返回绑定用户的 Saver；原具体持久化方法增加首参 UUID userId；冷启动 interruptActive 保留系统级操作。
- CheckpointSaver getLatest/put 增加首参 UUID userId。
- GitChangeSetStore find(UUID,String)、save(UUID,GitChangeSet)、delete(UUID,String)；MemoryStoreService find/put 增加首参 UUID。
- 新表 user_account 和 user_repository_config 遵循设计字段；bootstrap admin 固定 UUID 00000000-0000-0000-0000-000000000001，哈希通过 Flyway placeholder bootstrapAdminPasswordHash 注入。
- app.account.AccountService 提供 lock(UUID)、configuration(UUID)、toolContext(UUID)、register(String,String)、saveConfiguration(UUID,String,String,long)、blockers(UUID)、discardDraft(UUID,String)。lock 为调用方短事务锁用户行；toolContext 不锁，调用方在同一事务内先 lock 再受理运行。
- model/account/AccountToolContext：不可变、脱敏 toString；KEY 常量；userId()、repository()、token()、configVersion()、credentialError()；token 允许空，解密不可用作为 credentialError，普通聊天不中断。
- model/account/AccountFailure：运行时业务异常，status()/code()/getMessage()，供所有层映射错误。
- AccountPrincipal implements UserDetails，userId() 供 Controller 使用。
- GiteaClient 维持全局 API 地址但 forToken(String) 返回本次账号客户端，HTTP 连接池共享且无共享认证头；repositoryName(String) 提供规范化给 AccountService。全局 token 不再兜底。
- 前端依照设计 HTTP 接口；RepositoryConfig 返回 repository、tokenConfigured、configVersion、updatedAt；blockers 数组元素 sessionId、title、repository（运行可为空）、status；认证成功 userId/username。

## Task 1：持久化隔离

Owner: persistence agent。仅 backend/persistence、CheckpointSaver 接口、app/src/test/.../persistence。
- [x] 先编写迁移/两用户数据隔离的失败集成测试。
- [x] 新迁移初始化 admin、回填十表并建立复合约束；所有持久化读写显式 userId。
- [x] 实现绑定 Saver 并适配旧持久化回归测试。
- [x] Testcontainers 验证归属、upsert、父子错配、记忆同键和迁移保留。

## Task 2：认证和账号配置

Owner: account agent。仅 app/account、app/security、model/account、app/pom.xml 及其独立测试。
- [x] 先测试认证失败、密码哈希、token 加密和版本/状态冲突。
- [x] Spring Security 注册/登录/退出/CSRF，账号配置接口，锁定规则。
- [x] 通过 JdbcTemplate 访问新账号表，业务读取必须 userId。
- [x] 独立验证 HTTP 错误语义、密文不回显、CSRF。

## Task 3：页面

Owner: frontend agent。仅 frontend。
- [x] 在既有样式下增加登录/注册、账号设置和阻塞草稿交互。
- [x] 所有 mutation 添加 CSRF；跨账号/标签页身份变化取消请求和清空数据。
- [x] API 单元测试、npm test、npm run build。

## Task 4：应用/工具集成

Owner: root。ChatService/Controller/Configuration、Git 工具、MemoryTools、配置和其他 app 测试。
- [x] 工具测试覆盖两个账号、同一仓库不同 token、缺失上下文和无法选择他人仓库。
- [x] ChatService 事务内锁账号、读配置和登记运行；请求级构建 Agent，绑定 Saver/ToolContext。
- [x] Git 工具移除 repository 参数并改用账号配置，保留本地 diff/discard 与提交状态机。
- [x] 更新工具、摘要、Skills 集成测试，运行完整后端测试和前端构建。

## Task 5：审查、实际迁移和交付

- [x] 独立审查归属遗漏、凭据泄漏、锁顺序、异步串号与配置修改规则。
- [x] 生成一次性 admin 密码哈希和 token 主密钥到 gitignored 本地配置，不打印秘密。
- [x] 对当前 PostgreSQL 做只读预检和备份；在没有运行中任务及多仓库未确认写入阻塞的情况下应用迁移。
- [x] 验证 admin 密码、十表归属、原数据计数、旧密码不重置；不向真实 Gitea 仓库测试写入。

## Review Focus

跨账号使用已存在的 sessionId；同仓库并发凭据；配置更新与 begin 的竞争；SUBMITTING 不能删除；metadata 引用其他会话；注销后的迟到响应；Flyway 首次初始化与再次启动；保留其他未提交工作。

## Progress

- 2026-12-05：设计已批准；分工接口已明确。业务代码实施开始。

- 2026-12-05：实现与独立审查完成；异常 token 回归先复现、再修复。后端 123 项测试通过，前端 12 项测试通过，前后端构建通过。
- 实际数据库已备份并升级到 V13；十张业务表计数不变，全部归 admin。浏览器验证 admin 登录、13 个历史会话、3 个草稿、仓库设置及退出成功。仓库 agent-admin/metrics 已保留绑定，token 等待账号在页面配置。
- 部署配置和升级说明见 docs/multi-account-operations.md。修改保留在工作区，未提交或推送 Git。
