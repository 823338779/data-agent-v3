# 多账号、仓库绑定与 PostgreSQL 用户隔离设计

状态：用户已于 2026-12-05 确认设计并授权实施，包含初始化 admin 及迁移全部存量数据。

后续变更：用户于 2026-12-05 要求删除未使用的 `ai_session_index`，通过 V14 迁移执行。下文十表归属描述记录 V13 的历史设计，V14 后不再保留该索引表。

## 1. 已确认的需求

- 用户通过用户名和密码注册、登录。
- 每个账号独立配置一个 metric_store 仓库及其 Gitea token；可通过页面修改。
- 允许不同账号绑定同一个 metric_store 仓库；各自维护 token，账号业务数据仍独立。
- Git 工具通过 ToolContext 获取当前账号配置。
- PostgreSQL 中所有用户业务数据明确关联 user_id；会话、运行、消息、checkpoint、草稿、文件明细和长期记忆均隔离。
- 采用应用层显式传递 userId、SQL 按用户过滤、数据库复合外键约束归属的方案。
- 初始化用户名为 admin 的账号，初始密码使用用户在本聊天中指定的值；存量数据全部归属于 admin。
- 先确定设计方案，再进入实施计划和编码。

## 2. 方案选择及范围

已选择：应用层显式隔离 + 数据库归属约束。每次业务读写都明确使用 userId，不依赖前端过滤，不依赖模型遵守提示词，也不使用 ThreadLocal 隐式传递租户身份。

对比方案：在应用过滤之外增加 PostgreSQL RLS，可在数据库层过滤遗漏条件的查询，但需要维护连接池、事务和异步任务中的数据库身份。当前不采用，以保持业务调用链直白。复合外键约束写入归属，不能代替 SELECT 的用户条件。

本次包含账号注册、登录、退出、当前账号仓库配置，以及现有业务数据的用户隔离。不包含账号管理后台、跨账号授权、组织/团队、共享会话、忘记密码、邮箱验证、账号删除或多实例部署。

admin 是初始账号名称，不自动拥有读取其他账号数据的权限。

已确认的仓库共享规则：允许不同账号绑定同一远端仓库，不对 metric_store_repository 建立跨账号唯一约束。各账号独立保存和使用自己的 token，不复用其他账号的凭据。同一远端仓库内容共享，但会话、草稿和长期记忆不会因此共享。

其余已确认的设计：

- 沿用现有全局 Gitea API 地址；各账号在同一 Gitea 实例上配置 owner/repo 和 token。本次不支持账号自定义 Gitea 实例地址。
- 账号必须有完整仓库配置才能使用远端 Git 操作；尚未配置时仍可登录、普通聊天和使用长期记忆。
- 登录状态存于单实例服务端 HttpSession，闲置 30 分钟过期，服务重启后重新登录；不增加 JWT、刷新令牌或“记住我”。

## 3. 设计时的原有实现与改造边界

- ChatController 尚无认证，会话查询和删除只接收 sessionId。
- ChatService 使用共享的 GiteaClient，按提问创建 GitRepository 并传入 ToolContext。
- ReactAgent 的 Saver.begin 在返回 SSE 前执行，后续模型和工具调用切换到 boundedElastic 线程。
- PostgresSaver 及各 Service/Mapper 目前未接收 userId。
- GitBranchesTool 绕过 ToolContext，直接使用全局 GiteaClient；必须纳入统一账号上下文。
- MemoryTools 使用模型提供的 namespace/key，系统默认路径含 local-user；这些字段不能充当用户身份。
- Flyway V1–V12 创建的 chat_message 和 ai_session_index 虽非当前主要写入路径，仍可能保有数据，必须纳入隔离。
- 保留既有 Agent 循环、SSE 事件、Git 修改集状态机和按用户要求提交的规则。
- 工作区中正在进行的 Skills 功能及其文件不属于本设计改造范围。

## 4. 账号与登录

使用 Spring Security 的用户名密码认证与 HttpSession；不自行实现登录令牌协议。认证主体只持有 userId、username 等必要身份数据，不保存 Gitea token。

- username 去除首尾空白并转为小写，允许字母、数字、下划线、点和短横线，长度 3–64。数据库对规范化用户名加唯一约束。
- 密码不去空白、不截断。建议接受 4–72 个 UTF-8 字节，兼容用户指定的初始密码；BCrypt 存储，工作因子初始取 12。该长度与哈希参数属于本方案建议。
- 注册成功只创建账号及空的仓库配置，返回 201；页面随后引导登录，不同时提交仓库凭据。
- 登录成功更换会话标识，浏览器仅持有 HttpOnly、SameSite=Lax Cookie；生产 HTTPS 启用 Secure。本地 HTTP 开发允许不设 Secure。
- 所有修改请求，包括注册、登录、退出和配置更新，使用 CSRF 校验。提供匿名可访问的 CSRF 获取端点。
- 用户名不存在和密码错误使用相同的认证失败回执，不返回哈希或内部异常。
- 退出使当前 HttpSession 失效；后续请求必须重新认证。已受理的运行继续以原 userId 收尾，不能变成下一个登录账号的任务。前端退出时取消本页 SSE，沿用已有取消语义；不承诺撤销已发送的远端写入。

## 5. 数据模型

### 5.1 新表

`user_account`

| 字段 | 类型/约束 | 含义 |
|---|---|---|
| user_id | uuid，主键 | 服务端生成的永久账号标识 |
| username | varchar(64)，非空、唯一 | 规范化登录名 |
| password_hash | varchar(255)，非空 | BCrypt 哈希 |
| created_at | timestamptz，非空 | 创建时间 |
| updated_at | timestamptz，非空 | 更新时间 |

`user_repository_config`，注册时创建一行，与账号一对一：

| 字段 | 类型/约束 | 含义 |
|---|---|---|
| user_id | uuid，主键、外键指向 user_account | 配置归属 |
| metric_store_repository | text，可空 | 规范化 owner/repo，尚未配置时为空 |
| gitea_token_ciphertext | text，可空 | 加密后的 token，含解密所需版本及随机 nonce |
| config_version | bigint，非空，初始 0 | 配置乐观锁，每次成功修改递增 |
| updated_at | timestamptz，非空 | 最近保存时间 |

仓库名不强制必须字面等于 metric_store；metric_store 是此绑定的业务用途。沿用已有仓库地址解析能力，接受 owner/repo 及当前 Gitea 实例的仓库 URL，最终只保存规范化 owner/repo。

token 使用 AES-256-GCM 加密后落库；每次保存使用新的随机 nonce，并用 userId 绑定加密附加数据，避免密文被换绑到另一个账号。服务端主密钥由独立环境配置 `ACCOUNT_TOKEN_ENCRYPTION_KEY` 提供，使用 Base64 编码的 32 字节密钥，不进入数据库或版本库。密文格式保留版本号；本次不开发在线主密钥轮换功能。

缺少主密钥时，账号、历史和普通聊天仍可用；保存/使用 token 明确报告服务端凭据配置不可用，不保存明文或静默替换已有密文。密钥必须随部署备份保留；丢失后需要用户重新配置 token。

### 5.2 现有业务表

以下十张表全部增加 `user_id uuid NOT NULL REFERENCES user_account(user_id)`，无默认用户值：

| 表 | 归属链及附加约束 |
|---|---|
| chat_session | 会话直接属于用户；增加 UNIQUE(user_id, session_id) |
| chat_run | (user_id, session_id) 引用 chat_session；增加供子表引用的用户/会话/运行组合唯一键 |
| chat_message | 保留的历史表；(user_id, run_id) 引用 chat_run；助手回执自引用也加入 user_id |
| ai_session | (user_id, id) 引用 chat_session(user_id, session_id)，保持一对一 |
| ai_session_index | (user_id, session_id) 引用 ai_session(user_id, id) |
| ai_session_event | (user_id, session_id) 引用 ai_session；消息关联到同用户、同会话的 chat_run；回执自引用限定同用户、同会话 |
| chat_checkpoint | (user_id, session_id, run_id) 引用 chat_run 对应组合，避免引用其他会话的运行 |
| git_change_set | (user_id, session_id) 引用 chat_session；每会话仍仅一个当前修改集 |
| git_file_change | (user_id, session_id) 引用 git_change_set，保留文件顺序、null/空字符串语义 |
| agent_memory | 唯一键由全局 id_hash 改为 (user_id, id_hash) |

保留现有 sessionId、runId、消息 ID 等全局主键，不重建全部 ID；增加用户组合唯一键供复合外键引用。若另一用户提交已经被占用的 sessionId，按无权访问处理，不接管该会话，也不修改其 user_id。

ai_session_event 的 runId 目前在 metadata JSON 中。设计增加由 `metadata.runId` 派生的只读 run_id 列，以建立 (user_id, session_id, run_id) 外键，不引入第二个由应用维护的运行标识。消息事件必须有 runId；既有非消息事件可为空。现有 chat_message_position/chat_request_position 自引用约束改为带 user_id、session_id 的组合引用。

业务删除仍沿会话关系级联；关闭删除其他用户数据的路径。账号删除不在本次范围，账号外键使用限制删除，避免误删账号时连带清空所有业务数据。

主要查询索引调整为用户前缀：

- chat_session(user_id, updated_at DESC, session_id)。
- chat_run(user_id, session_id, run_no)，以及查询某用户 RUNNING 记录的部分索引。
- ai_session_event(user_id, session_id, seq)。
- chat_checkpoint(user_id, session_id, checkpoint_id DESC)。
- git_change_set(user_id, status)，供配置变更检查。
- git_file_change(user_id, session_id, file_sequence)。
- agent_memory(user_id, id_hash) 唯一索引。

Flyway schema history、数据库目录和序列属于系统元数据，不是账号业务数据，不增加 user_id。

### 5.3 持久化访问规则

- 对外业务服务明确接收 userId；select/update/delete/upsert 均在 SQL 中限定用户，不能先做全表查询后由 Java 过滤。
- 根记录从已认证身份写入 user_id；子记录使用同一个受信任 userId，并由复合外键核对父记录归属。
- 禁止账号业务路径调用无用户条件的 selectById、deleteById 或全局 recent。
- upsert 的冲突处理不得更新记录归属；碰到其他用户的全局 ID 时返回无权访问，而不是覆盖。
- 登录按 username 查账号、注册检查用户名唯一性，以及单实例启动时批量收尾遗留 RUNNING，是明确的系统操作例外；不暴露给用户调用，也不读取其他用户内容到响应。
- 未归属当前用户的对象与不存在对象统一返回 404；列表只返回当前用户的数据。

## 6. 用户身份与 ToolContext 调用链

一次提问的流程：

1. Spring Security 验证登录，从 Principal 取得 userId。
2. 应用服务在短事务内锁定当前 user_account 行，校验会话归属，读取当前仓库配置版本，并登记 chat_run。
3. 为本次运行创建不可变 AccountToolContext，携带 userId、规范化仓库、configVersion 及可用时的 token；配置缺失时有明确的未配置状态。
4. 创建绑定 userId 的 Saver 适配器和本轮 GitRepository。适配器把 userId 显式传入 PostgresSaver，所有异步保存和取消收尾继续使用同一个用户身份。
5. 将账号配置对象放入 ToolContext；RunnableConfig 可携带 userId 等非敏感元数据，不能保存 token 到持久状态。
6. 结束入场事务后再进行模型和远端 HTTP 调用，不在 SSE 或网络请求期间持有数据库锁。

账号配置在本轮内固定，后续轮次重新读取。不同用户可以并发执行；同一用户不同会话仍可并发；同一会话只允许一个 RUNNING，延续既有行为。

保持通用 Agent/Saver 接口不依赖 Web 登录对象。应用层创建用户绑定的 Saver；PostgresSaver 及具体 Service/Mapper 显式接收 userId。不在异步线程中重新查询当前 HTTP 登录用户，不复用包含凭据的全局可变对象。

账号 token 仅存在于服务端凭据组件及运行时工具上下文。AccountToolContext 的日志表示必须隐藏 token；禁止把整个 ToolContext 序列化到日志、模型消息、SSE、工具回执或 checkpoint。复用 HTTP 连接池可以，复用可变 Authorization 头不可以。

这与 Spring AI Alibaba 2.1.x 的服务端掌控 ToolContext、身份来自已验证请求的思路一致：[工具与工具调用](https://www.java2ai.com/docs/frameworks/agent-framework/tutorials/tools/)。本次参考该设计方式，不迁移现有 Agent 实现到另一套框架。

## 7. Git 与长期记忆

### 7.1 Git 工具

- git_branches、git_list、git_search、git_read、git_begin_edit 不再让模型选择 repository；仓库来自账号绑定，branch/path 等业务参数保留。
- 无账号上下文时拒绝执行，不回退全局 token、匿名用户或默认仓库。
- GiteaClient 的请求使用本轮账号凭据；全部远端读取、提交和提交结果核对都走相同路径。
- GitChangeSetStore.find/save/delete 接收 userId；文件明细查询和批量写入也带 userId。
- draft 保存当时的 repository、branch、baseCommitSha。提交前确认其仓库与当前绑定一致。更新同仓库 token 不使草稿失效。
- 保留 DRAFT → SUBMITTING → COMMITTED 状态机；明确拒绝保留 DRAFT，结果不明保留 SUBMITTING；再次调用只核对结果，不重发 POST。
- 401 明确提示账号 token 未配置或无效；403 提示权限不足；不再把认证失败描述为文件冲突。
- git_diff、git_discard 的纯本地操作只依赖用户归属和修改集状态，不要求远端可用或 token 有效，避免无法处理草稿。
- 全局 CHAT_GITEA_TOKEN 不再作为账号的隐式后备凭据。全局 API 地址继续保留。
- 多账号操作同一远端仓库时，各自草稿独立；远端提交冲突沿用已有冲突处理，保留提交者的草稿，不覆盖另一账号已提交的修改，也不自动合并或强制提交。配置变更只检查当前账号的运行和草稿。

### 7.2 长期记忆

- MemoryTools 从 ToolContext 读取 userId；模型只能提供 namespace/key/value。
- 存储层以 userId + 原有 id_hash 唯一定位，id_hash 继续编码 namespace/key，避免重写所有旧记忆键。
- 不同用户使用相同 namespace/key，内容互不影响；模型伪造其他用户名的 namespace 也只能读写当前用户空间。
- 保留已有 namespace 和默认偏好路径以兼容 admin 的存量记忆；路径中的 local-user 只视为历史业务路径，不再承担身份或权限含义。
- 本次不增加跨用户记忆搜索、共享记忆或公共记忆区。

## 8. HTTP 接口契约

所有响应使用 JSON（SSE 除外），账号/配置/历史接口设置 no-store。业务接口不接受 userId 参数；账号主体来自登录状态。

| 方法与路径 | 输入 | 结果及权限 |
|---|---|---|
| GET /api/auth/csrf | 无 | 匿名可访问，返回 CSRF token 与请求头名 |
| POST /api/auth/register | JSON：username、password | 匿名 + CSRF；201 返回 userId、username；用户名冲突 409 |
| POST /api/auth/login | 表单：username、password | 匿名 + CSRF；交由 Spring Security 认证，200 返回 userId、username；失败 401 |
| POST /api/auth/logout | 无请求体 | CSRF；使当前会话失效，204 |
| GET /api/auth/me | 无 | 当前 userId、username；未登录 401 |
| GET /api/account/repository | 无 | 当前用户的仓库、tokenConfigured、configVersion、updatedAt；不返回 token 或密文 |
| PUT /api/account/repository | JSON：repository、可选 token、expectedVersion | 保存当前用户配置，200 返回相同公开结构；详见下一节 |
| GET /api/account/repository/blockers | 无 | 只返回当前用户 RUNNING 和 DRAFT/SUBMITTING 的 sessionId、标题、仓库与状态，供配置冲突说明 |
| DELETE /api/conversations/{sessionId}/git-draft | 无请求体 | 仅删除当前用户 DRAFT；RUNNING/SUBMITTING 为 409；不存在或非本人为 404；成功 204 |
| GET /api/config | 无 | 保留模型/工具公开配置；调整为登录后访问 |
| POST /api/chat/stream | 原有 sessionId、message | 验证身份及会话归属后受理 SSE |
| GET /api/conversations | 无 | 当前用户最近会话 |
| GET /api/conversations/{sessionId} | 无 | 仅当前用户历史 |
| DELETE /api/conversations/{sessionId} | 无 | 仅当前用户；RUNNING 或 SUBMITTING 时返回 409，避免丢失待确认的提交 |

错误结构沿用 `{code, message}`，需要展示阻塞会话时附加当前用户的 blockers。主要错误：AUTHENTICATION_REQUIRED/INVALID_CREDENTIALS（401）、CSRF_INVALID（403）、NOT_FOUND（404）、USERNAME_TAKEN/CONFIG_VERSION_CONFLICT/ACCOUNT_HAS_ACTIVE_RUN/PENDING_GIT_CHANGES/COMMIT_PENDING（409）、REPOSITORY_NOT_CONFIGURED（工具业务错误）、CREDENTIAL_STORAGE_UNAVAILABLE（503）。参数无效返回 400。

原有 ChatExceptionHandler 把所有 ResponseStatusException 转成模型未配置消息的行为必须调整，认证、账号配置和归属错误保留各自业务语义。

## 9. 配置变更规则

### 9.1 保存语义

- repository 必须明确提供且非空；本次不提供解绑接口。
- 首次配置 token 必填。token 省略表示保留原 token；显式空字符串不表示删除，返回 400，避免误清凭据。
- 同一仓库可只替换 token；换仓库必须显式提供 token，不能无意沿用原仓库凭据。
- expectedVersion 必须等于当前 configVersion；过期返回 409，前端刷新后由用户重新提交，防止多标签页覆盖。
- 保存只校验本地格式和变更业务规则，不创建远端 commit，也不声称已验证 Gitea 写权限；真实调用返回准确的认证/权限错误。token 需要 write:repository 且所属 Gitea 账号有目标仓库写权限。

### 9.2 运行与草稿约束

| 情况 | 保存同仓库 token | 更换仓库 |
|---|---|---|
| 当前账号任一会话 RUNNING | 拒绝，等待运行结束 | 拒绝，等待运行结束 |
| 没有 RUNNING，但存在 DRAFT | 允许；草稿保留 | 拒绝；用户先提交或明确放弃草稿 |
| 没有 RUNNING，但存在 SUBMITTING | 允许；新 token 用于下次核对 | 拒绝；必须先确认提交结果 |
| 仅有 COMMITTED 或没有修改集 | 允许 | 允许 |

配置更新和新运行入场都先锁同一 user_account 行，再检查/写入，防止“检查无活动运行后，新运行与配置变更同时发生”。删除会话/草稿使用相同的账号→会话锁顺序，并重新检查 RUNNING/SUBMITTING。锁只覆盖短数据库事务，不覆盖 Gitea 调用。

更换仓库不会清空旧聊天、记忆、checkpoint 或已提交记录。Git 工具始终以当前绑定为操作目标；已提交的旧修改集可供本地 diff/回执展示，git_commit 返回已有回执时不能再次远端写入；git_begin_edit 可在当前绑定仓库开始新修改集。旧消息中的仓库名不具有访问授权作用。

配置失败不修改版本、不替换 token、不清理草稿。token 更新后从下一次运行生效。全局 Gitea 实例地址改变属于部署迁移，不等同于账号换仓库，不自动把已有草稿映射到另一实例。

## 10. 页面行为边界

本阶段确定行为，不重新设计现有聊天页面的视觉样式：

- 未登录展示注册/登录入口，成功后进入当前账号工作区。
- 当前账号设置可查看和修改仓库，token 输入只写不回显；已配置时显示“已配置”，留空提交时由前端省略 token 字段。
- 保存被运行或草稿阻塞时列出本人相关会话，允许跳转查看；DRAFT 可由用户确认后单独放弃，SUBMITTING 只能查询结果。
- 没有仓库配置时明确提示去配置，普通聊天仍可使用。
- 退出、401 或账号切换时清空聊天视图、输入草稿、配置表单和请求缓存，取消当前页面请求；按 userId 重新挂载工作区，迟到响应不得写入新账号页面。
- 同源标签页通过账号状态变更通知刷新身份并清空旧工作区；通知只携带事件，不携带凭据。
- 密码和 token 不保存到 localStorage、sessionStorage 或前端持久缓存。

## 11. 存量迁移与初始化

使用新的 Flyway 迁移，不修改已执行的 V1–V12。本设计不执行迁移。

1. 升级停写并备份，检查全部业务表、孤立引用以及现存未完成修改集的仓库分布；不能删除或覆盖旧数据来绕过迁移错误。
2. 初始化 user_account 的 admin，并建立空的仓库配置。初始密码取用户已指定值，明文不得写入迁移、设计文件或日志；部署阶段生成 BCrypt 哈希，通过一次性 `BOOTSTRAP_ADMIN_PASSWORD_HASH` 配置供迁移写入。测试使用独立测试密码哈希。
3. 给十张既有业务表补上 user_id，所有现有记录回填 admin 的 userId；随后建立 NOT NULL、用户外键、组合归属约束和索引。包括旧 chat_message、ai_session_index 和全部长期记忆，不遗漏历史表。
4. 注册新账号创建空用户空间，不复制 admin 的数据或 token。Flyway 已执行后不再重复初始化，也不在每次启动时重置 admin 密码。
5. 存量仓库凭据不自动分发：CHAT_GITEA_TOKEN 不复制给所有用户。admin 通过页面配置自己的 token。
6. 若只有一个未完成草稿目标仓库，可将它作为 admin 的初始仓库字段，token 仍待配置。同仓库补 token 允许 DRAFT/SUBMITTING，便于继续编辑或核对结果。
7. 若存量未完成修改集跨多个仓库，升级前必须先核对 SUBMITTING，并由用户决定如何处理其他仓库 DRAFT，再切换到一账号一绑定模式；不能自动放弃或跨仓库提交。没有未完成修改集时，admin 仓库为空，由页面配置。
8. 历史 namespace、内容、文件顺序、提交标记、commit SHA 与各业务 ID 保持不变。发现不满足复合外键的旧记录，迁移明确失败并定位记录，不能静默删除。
9. 发布过程安排停机窗口；迁移后旧版本无法继续写入无 user_id 的数据。回退使用部署前备份和对应旧版本，不提供自动破坏性降级 SQL。

当前已确认初始化账号和存量归属；迁移前的实际数据核对、一次性初始化配置和主密钥设置属于后续实施/部署事项，不在本轮执行。

## 12. 验收标准

1. 注册两个账号，相同 namespace/key 的长期记忆各自保存、恢复和更新，互不影响。
2. A 不能列出、读取、续聊或删除 B 的会话；手工提交 B 的 sessionId 不产生任何 B 数据变化。
3. A 不能读取或覆盖 B 的 checkpoint、run、修改集和文件明细；数据库拒绝归属不一致的父子记录。
4. A/B 并发调用 Git 工具时，模拟 HTTP 服务收到的仓库和 Authorization 分别匹配各自配置；覆盖分支、读取、提交及结果核对路径。
5. 工具缺失账号上下文不能访问默认仓库；模型构造 repository/userId 参数不能改变账号归属或远端目标。
6. token 不出现在配置 GET、模型请求正文、SSE、工具回执、日志或 checkpoint；密码落库为哈希，token 落库为密文。
7. RUNNING 与配置更新并发、过期 configVersion、DRAFT 换仓库、SUBMITTING 换仓库均得到规定结果；同仓库 token 更新后可以恢复核对。
8. 退出并登录另一账号、标签页切换账号、旧请求迟到时，页面不显示前一个账号的数据；未经认证请求不能访问业务 API。
9. 含 V12 数据的升级测试保留全部记录并归入 admin；新账号为空；初始化不会覆盖已有密码；所有十张表 user_id 非空。
10. 原有 SSE 取消、单会话并发限制、Git 不确定提交不重发、草稿恢复和事务回滚测试继续通过。
11. 两账号可成功绑定同一仓库；Git 请求分别携带各自 token，草稿和记忆互不可见；修改一方配置不影响另一方。同仓库提交冲突按既有语义拒绝并保留提交者草稿。

## 13. 评审与实施衔接

确认本设计后，才编写逐项实施计划。实现沿用 Java 17、现有 Spring Boot/Spring AI、MyBatis-Plus、PostgreSQL 与 React，不重构无关模块。

构建者可决定类的最终拆分、索引/约束名称、组件样式和具体测试夹具；不得自行改变用户归属边界、初始账号归属、配置冲突语义或凭据对外不可见的规则。

2026-12-05 已进行一次独立构建者审阅：未发现影响后续制定实施计划的未决技术问题。第 2 节标明的产品默认项仍须由用户随本文确认；该审阅不表示已获实施授权。

2026-12-05 用户明确确认允许不同账号绑定同一仓库，已更新需求、约束与验收标准。此确认仅确定共享仓库规则，不改变当前只设计、不编码的阶段要求。

参考：

- [Spring AI Alibaba 2.1.x：工具与 ToolContext](https://www.java2ai.com/docs/frameworks/agent-framework/tutorials/tools/)：服务端受控身份和工具上下文。
- [Spring Security：认证持久化与会话管理](https://docs.spring.io/spring-security/reference/servlet/authentication/session-management.html)：使用框架会话认证及持久化机制。
- [PostgreSQL：约束](https://www.postgresql.org/docs/current/ddl-constraints.html)：组合唯一键和复合外键设计依据。
