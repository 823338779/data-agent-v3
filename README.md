# Data Agent

在 IntelliJ IDEA 中打开 `data-agent/pom.xml` 即可导入工程。产品根 POM 聚合 `backend/`，统一管理 Java 21 和 Spring Boot 4.2.0。`backend/pom.xml` 是六个后端 Java 子模块的 Maven 父工程与聚合入口。React 19 前端位于 `frontend/`，使用 TypeScript、Vite 和 npm 独立构建。

## Java 模块与依赖方向

| `backend/` 下的子模块 | 职责与调用入口 | 直接依赖的 产品模块 |
| --- | --- | --- |
| `model/` | 定义模型消息、`ModelClient` 和会话异常 `SessionException`，负责 Responses API 请求编码与流式响应解析。 | 无 |
| `tool/` | 定义 `AgentTool`，由 `ToolRegistry` 发布并分派时间查询、时区换算、记忆读写、技能加载及 Git 目录和文件读取工具。 | `model`、`persistence`、`memory` |
| `memory/` | 组装长期记忆快照及模型提示词，读取内置技能目录和正文。 | `persistence` |
| `agent-runtime/` | 通过 `AgentRunner` 驱动一次运行，由 Spring AI Alibaba 的 `ReactAgent` 调度业务模型与工具。 | `model`、`tool`、`memory`、`persistence` |
| `persistence/` | 定义并实现 `SessionStore` 和 `MemoryRepository`，集中维护实体、Mapper、持久化服务、建表脚本和启动恢复。 | `model` |
| `app/` | 装配 Spring Boot 应用及持久化实现，通过 HTTP 和 SSE 暴露会话与运行入口，并为 Git 工具提供环境部署来源。 | `agent-runtime`、`tool`、`model`、`persistence` |

各模块的单元测试随实现存放；需要完整 Spring 应用和数据库的集成测试在 `backend/app/` 运行。可在 data-agent 目录运行 `mvn -pl backend/memory -am test`，只构建长期记忆及其依赖并执行对应的单元测试。

## 后端开发约定

Java 生产代码和测试代码中的局部变量都要显式声明类型，增强 `for` 循环和 `try` 资源声明也遵循此约定，禁止使用 `var`。

每个 Run 创建独立的 `ReactAgent`（Spring AI Alibaba 2.1.0.1）。模型节点通过 Spring AI 的 `ChatClient` 调用一次业务模型，正文增量沿用会话 SSE。每次调用前，运行时纳入已收到的补充，再按预算组装模型上下文。同一条助手消息中的工具按顺序交给 `ToolExecution`，写完该批回执后才开始下一次模型调用。提交最终答复时若有新补充，服务在原 Run 内继续。摘要调用独立计数。

所有工具都实现 `AgentTool`。每个工具都是 Spring Bean，`ToolRegistry` 按 Spring 注入顺序保存工具列表。注册表统一校验参数并返回待执行操作。运行时校验运行状态并按助手消息位置去重。本地工具在同一事务内执行并保存回执；平台和 Git 读取在事务外执行，写入回执前再次校验运行。记忆工具接收已绑定 Agent 的读写入口，在待执行操作内按 `action` 分派读写。

持久化模块在 `com.datagent.persistence` 下按职责分包：`entity` 存放数据库实体，`mapper` 存放 MyBatis Mapper，`service` 存放持久化服务，`mapping` 存放 MapStruct 转换器。检查点和运行视图的映射在编译期生成。后端使用 MyBatis-Plus 3.5.16，长期记忆通过 Mapper 执行带版本条件的更新。在持久化模块内定义 MyBatis Mapper 接口，使用 `@Mapper` 和 `BaseMapper<T>` 获得基本增删改查能力。条件查询优先使用 Lambda Wrapper 引用实体属性。实体按需使用 Lombok 的 `@Getter`、`@Setter`，构造器注入可使用 `@RequiredArgsConstructor`。

单用户会话、运行及完整消息保存在 Docker PostgreSQL 的 `data_agent_v3` 库。业务读写使用 MyBatis-Plus 的 `IService` 与 Lambda Wrapper。后端按单实例启动，接收请求前会释放上次进程中断的运行。

业务实体统一继承 `BaseEntity`。`tenantId` 使用 `Long` 对应数据库列 `tenent_id`，时间字段使用 `Instant` 映射 `timestamptz`。MyBatis-Plus 的实体删除操作会标记逻辑删除；普通更新保留创建时间和所属租户。每张 PostgreSQL 业务表都包含五个审计字段。新记录的 `is_deleted` 默认为 `false`，`tenent_id` 默认为固定租户 `1`。数据库在插入时填写 `create_at` 和 `update_at`，更新时刷新 `update_at`。将 `is_deleted` 改为 `true` 会记录 `delete_at`，恢复时清空。应用启动时自动升级旧表，已有的会话时间、运行起止时间、补充消息收件时间和检查点更新时间用于回填，缺少时间记录的旧行使用迁移时间。

## 本地运行

在工作区根目录执行 `docker compose -f infra/compose/compose.yml run --rm data-agent-db-init` 初始化独立数据库。后端的数据库地址、账号和密码统一填写在[配置文件](backend/app/src/main/resources/application.properties)中。本地连接 `localhost:5432/data_agent_v3`，账号为 `data_agent`。在 data-agent 目录打开两个终端。后端运行在容器内时使用 Compose 主机名 `postgres`。

默认模型端点为本机 Ollama 的 `http://localhost:11434/v1/responses`，模型名为 `qwen3.5:9b`。通过 `agent.model.endpoint`、`agent.model.name`、`agent.model.token` 配置完整请求 URL、模型名和可选凭据。`agent.model.timeout` 限制请求发出到收到响应体首字节的等待时间（默认 120 秒）。

模型层使用 Spring AI 2.1.0 的 `OpenAiResponsesChatModel`。兼容端点需提供标准 Responses 事件和终止快照（含 `id`、`model`、`created_at`）。端点报告用量时需提供 `input_tokens`、`output_tokens` 和 `total_tokens`。收到完整终止事件和流结束标记 `[DONE]` 后，客户端即可交付结果。单独收到 `[DONE]` 按断流处理。

服务使用无状态 Responses API，每次随 `input` 提交上下文，通过 `call_id` 关联工具调用和回执。正文按事件增量显示，工具只在收到完整的 `response.completed` 后执行。本机 Ollama 0.32.1 耗尽输出预算时也可能报告 `completed`，因此当端点报告的输出 token 数达到请求上限时，客户端将其作为可能截断处理。

在第一个终端启动后端：

```powershell
mvn -pl backend/app -am compile spring-boot:run
```

第二个终端启动前端（推荐使用 Node.js 24 和 npm）：

```powershell
cd frontend
npm ci
npm run dev
```

打开 Vite 输出的本地地址（默认 `http://127.0.0.1:5173`），输入业务数据库配置的登录账号和对应密码，再到「账号设置」粘贴指标平台签发的 Agent 访问令牌。绑定成功后，返回对话，选择环境并发送“这个环境有哪些指标？”。回复会逐步显示，展开工具条目可查看参数与结果。左侧可新建对话，也可按首条提问找回最近有过交互的 50 个会话。窄屏点击左上角按钮展开侧栏。保存含 `session` 参数的网址可直接回到同一会话。

### 登录账号

后端首次启动会在业务库创建 `agent_account` 表。部署者生成 BCrypt 哈希，再在业务库写入单用户账号。`account_id` 固定为 `owner`，作为指标平台绑定的稳定 ID。`username` 是用户在登录表单里输入的账号。更新数据库中账号或哈希后，后续登录会读取新值。

```sql
INSERT INTO agent_account (account_id, username, password_hash)
VALUES ('owner', 'owner', '<BCrypt 哈希>')
ON CONFLICT (account_id) DO UPDATE
SET username = EXCLUDED.username, password_hash = EXCLUDED.password_hash;
```

### 环境绑定与 dbt 资产

启动后端前配置以下参数。后端通过指标平台的 `list_query_environments` 获取可选环境，通过 `get_query_environment_source` 解析会话环境的生效部署。

| 后端配置 | 用途 |
| --- | --- |
| `AGENT_PLATFORM_URL` | 指标平台根地址，默认 `http://127.0.0.1:8090`。跨主机部署使用 HTTPS。 |
| `AGENT_PLATFORM_TOKEN_ENCRYPTION_KEY` | 用于加密已绑定的令牌。使用持久保存的 32 随机字节，并以标准 Base64 编码后注入。 |
| `AGENT_PLATFORM_EXPECTED_TENANT_ID`、`AGENT_PLATFORM_EXPECTED_IDENTITY_ID` | 复用已有会话或长期记忆的旧库时，首次绑定需填写原平台的租户 ID 和只读身份 UUID。 |
| `SERVER_SERVLET_SESSION_COOKIE_SECURE` | HTTPS 部署设为 `true`。 |
| `AGENT_ASSETS_GIT_REPOSITORY` | 可选。默认从会话环境取得 HTTP、HTTPS 或 SSH 仓库地址。配置此项时仅接受与配置完全一致的来源，也可指定受信任的本地仓库。后端系统账号须能通过 Git 非交互地只读访问对应仓库。 |
| `AGENT_ASSETS_GIT_CACHE` | 后端可写的 Git 对象缓存目录，默认位于系统临时目录的 `data-agent-dbt` 子目录。 |

先升级指标平台，在「账号管理」为原本使用的只读账号签发令牌。为 Data Agent 配置业务库登录账号及后端加密密钥。复用旧库时，先核对并注入原平台身份。无法核对归属时，为新版准备空库并保留旧库。完成账号设置中的绑定后，清理启动配置里原先使用的 `AGENT_PLATFORM_USERNAME` 和 `AGENT_PLATFORM_PASSWORD`。同一身份可以手动替换令牌。解除连接会清除本地凭据，保留已绑定的平台身份。

新会话创建时只保存环境 ID。界面按该 ID 从平台环境列表取得当前名称，取不到名称时展示 ID。切换环境需要新建会话。升级前缺少绑定信息的会话保留历史，只供查看。API 客户端登录后通过 `GET /api/environments` 读取可选项，再以 `{"environmentId":"<选中的 UUID>"}` 调用 `POST /api/sessions`。API 认证与浏览器相同，登录前后分别从 `GET /api/auth/session` 获取当前 CSRF 值，写请求需携带 `X-CSRF-TOKEN` 和会话 Cookie。

回答已部署资产问题时，Agent 经 Metric Platform MCP 调用 `search_assets`、`search_metrics`、`get_metric_definition`、`list_metric_dimensions`，需要核对原文时调用 `read_resource_source`。同轮固定一个生效构建。源码按资源定位，回执的 `nextOffset` 用于续读。

探索 Git 工程时，模型可用 `list_directory({})` 查看根目录，再用返回的相对路径浏览子目录，或用 `read_file({"path":"dbt_project.yml"})` 读取文件原文。目录和文件同样支持分页。仓库可能含草稿、停用模型或示例，部署资产以平台目录为准。

仓库地址、分支、提交号由后端从会话环境解析并核验，只读凭据由后端持有。工具的路径从仓库根目录算起。其可读范围是该部署提交中的仓库文件，适合存放可交给当前会话模型阅读的定义和文档。

同一会话可以跟随其环境的新部署。历史回答继续供用户查看，模型使用其中的资产信息前会用平台复核构建版本。重新部署后，模型保留原问题，并按新版本重新核实口径。Git 分支与部署不一致时，Git 工具会报告原因。业务取数使用独立的查询能力。

回答开始后，只要本轮仍可补充，输入框就显示「补充本轮」。正在生成的文字和已执行的工具不会撤回；补充在下次业务模型调用前纳入同一轮，即使上一段回答已经结束，也不另开会话或 Run。「等待纳入」表示服务端已收件但尚未写入对话；若本轮中断，未纳入的原文显示为「未使用」，可手动复制重发。每 Run 最多 30 次业务模型请求，开始最后一次请求的取件时关闭补充入口。单条补充最多 2 KiB UTF-8，每 Run 最多 8 条且累计最多 8 KiB。

### 远程建模会话

在后端配置 `AGENT_MODELING_GIT_REPOSITORY` 为受信任的 Git HTTPS 或 SSH 仓库，用部署账号的非交互凭据授予创建及更新 `agent/*` 的权限。Git 凭据由部署环境保管。缓存位置由 `AGENT_MODELING_GIT_CACHE` 指定，每个副本可以独立使用临时磁盘。公开仓库的匿名读取与推送权限分别配置。

登录后选「模型编辑」，选择起点分支。系统在当时的提交上创建 `agent/<会话ID>`。模型用 `load_skill` 加载 `dbt-modeling`，通过 `list_directory` 和 `read_file` 按提交读取项目；`edit_model_files` 将同一次修改中的 `models/` YAML 一起推送。回执包含路径和提交号。Git 保存成功后即可在下一轮追问定义，真实查询和部署另行验证。遇到并发提交时需要重读新版本。遇到网络中断，下一次写入会先核对原提交；聊天页显示最近确认的 SHA，并在各次工具调用上保留最终回执。如果发送期间实例退出，远端仍指向原父提交且无法判断传输结果，页面会继续显示待核对；原运行已结束时，网络恢复后可以在原会话重新提出修改。若原发送仍在观察期内，服务先等待；观察期结束后，用户新请求中的实际修改可与原候选基于同一父 SHA 比较推送。服务根据远端接受的提交分别记录两笔结果。环境问答仍选择指标平台环境。

多副本部署统一设置 `AGENT_CLUSTER_ENABLED=true`，各副本连接同一 PostgreSQL。首次从单副本切换时先结束旧版本的活跃 Run。服务通过数据库租约保护活跃运行（10 秒续租，60 秒过期），Spring Session JDBC 保存浏览器登录和 CSRF 会话。它由工程 Boot BOM 管理，使用 Apache-2.0 许可，复用现有 JDBC 驱动与连接池。启动事务串行初始化业务和登录会话表。切换会话存储后原单实例浏览器需重新登录。

## 打包

```powershell
mvn clean verify
npm --prefix frontend ci
node --test frontend/test/account-api.test.mjs frontend/test/chat-api.test.mjs frontend/test/steer-state.test.mjs
npm --prefix frontend run build
```

后端测试需要运行 Docker，Testcontainers 自动启动隔离的 PostgreSQL，原有 Mapper 探针继续使用 H2。后端产物为 `backend/app/target/app-0.1.0-SNAPSHOT.jar`，前端静态文件输出到 `frontend/dist/`。分别部署时，将 `/actuator/health` 与 `/api/` 转发到后端，并关闭 SSE 路径的代理响应缓冲。

### 长对话与上下文

近期问答直接进入模型上下文。较早的长工具结果在模型上下文中只保留有界预览。默认保护最近 4 个历史轮次；轮中预算占用达到 75% 时优先保护最新 5 条工具结果，接近硬预算时优先保留最近一批。普通预览最多 1000 个 UTF-16 单元，失败结果使用双倍预览。

工具回执在本轮交给模型续答。所有内置工具均使用 `AgentTool.includeResultInHistory()` 的默认值 `true`，调用参数、成功回执和错误回执都会进入后续轮次的历史和摘要。资产搜索在跨轮回放时保留筛选条件、资产列表及是否还有后续页，省去旧查询的游标值。工具可以覆盖此方法以控制历史回放。跨轮检查点随成功 Run 提交，聊天界面仍展示原始消息。

`agent.context.window`（默认 32768）必须按实际端点配置；`agent.context.answer-tokens`（默认 8192）和 `agent.context.summary-tokens`（默认 4096）分别限制普通回复和摘要的输出。预检用协议 JSON 的 UTF-8 字节数加固定余量做保守估算，不等同于端点的精确 token 计数。若原问题或工具调用参数本身太长，且无法安全压缩，返回明确错误。上下文压缩节省模型输入，不删除原始数据，也不减少数据库保留容量。

### 每轮模型调用统计

可按 `run_id` 查询 PostgreSQL 表 `agent_run_usage`。每个新 Run 创建一行，`business_calls` 和 `summary_calls` 在发起业务或摘要模型调用时分别加一，失败与中断计入次数。升级前的历史 Run 没有统计行。

`input_tokens` 和 `output_tokens` 分别累加端点实际报告的输入和输出 token，未收到该项报告时为 NULL。`input_reported_calls` 和 `output_reported_calls` 表示各自覆盖的调用数，少于本轮总调用数时，用量为部分合计。统计不参与上下文预算估算。模型层记录 Spring AI 在完成或截断时交付的 `response.usage`。若框架直接抛出生成失败异常，本次调用只计次数。

### 跨会话长期记忆

长期记忆适用于当前的单用户部署。每个 Agent 在 PostgreSQL 里只存一条记录，整份正文是一个 `TEXT` 字段（最多 2000 UTF-8 字节，包含换行）。新会话会读取最新版本；它和会话历史、上下文压缩摘要相互独立。

| 示例 | 行为 |
| --- | --- |
| 以后经营周报金额单位默认用万元 | 明确保存或更新这个范围的默认单位。 |
| 这次周报用元 | 只覆盖本次，不改变已保存默认值。 |
| 你记住了什么？ | 查看当前 Agent 已保存的整份文本。 |
| 把记忆「经营周报金额单位默认用万元」改为「经营周报金额单位默认用元」 | 精确替换该行。 |
| 忘记「经营周报金额单位默认用元」 | 从生效记忆删除该行，不删除旧聊天。 |
| 这次忽略记忆 | 模型仍收到记忆快照和本轮工具回执，并按用户要求仅依据本轮提供的事实回答。 |
| 总结这次会话中值得记住的偏好 / 整理长期记忆 | 模型结合原话与快照给出候选或建议，具体变更需用户明确指定。 |
| `/session-summarize` 或 `/memory-organize` | 分别按内置步骤总结会话偏好或整理长期记忆。可在命令后补充范围，如 `/memory-organize 仅检查周报偏好`。 |

`memory.edit` 的 `old_string` 须从最新正文逐字复制，保留标点、空格数量及全角半角。片段须在同一行内，且在整份记忆中只出现一次。`new_string` 替换该片段，空字符串表示删除。匹配失败或快照已过期时，回执会带上当前正文供模型重新复制。

系统提示词通过 `<available_skills>` 平铺各技能的名称、描述及可选标签。模型根据自然语言、`/技能名` 或技能描述中的别名选择技能，通过 `load_skill` 按需获取正文。新增技能只需添加带名称和描述的 `skills/<目录名>/SKILL.md`。

模型须支持流式工具调用。以真实工具回执为准：若有待处理的补充、容量不足或遇到版本冲突，不能把未发生的变更报告为成功。
