# runtime-impl

本地 ReAct Agent 对话工程：Spring Boot / Spring AI 服务端与 React 对话工作台分开组织。推理、工具执行和结果回填由本地代码控制，不依赖 Spring AI Alibaba 或 Graph。

## 目录

```text
runtime-impl/
├── pom.xml                 # Maven 聚合工程与依赖版本管理
├── mvnw / mvnw.cmd          # Maven Wrapper 3.9.16
├── backend/
│   ├── pom.xml              # Spring Boot 4.2.0 / Spring AI 2.1.0
│   ├── agent-runtime/       # ReAct 执行循环、事件、会话状态、Saver 和运行时单测
│   ├── persistence/         # PostgreSQL Saver、MyBatis-Plus 和 Flyway 迁移
│   └── src/
│       ├── main/java/com/metricplatform/runtimeimpl/
│       │   ├── api/         # SSE API、输入校验与基础工具
│       │   └── config/      # 服务端真实模型配置
│       └── test/            # 应用、HTTP 协议及数据库集成测试
├── frontend/
│   ├── package.json         # React 19 / TypeScript / Vite
│   └── src/                 # 对话 UI、SSE 客户端和状态测试
└── docs/superpowers/         # 设计、API 契约与验证计划
```

## 本地启动

需要 JDK 17 或更高版本、Node.js 22.12+（本次使用 Node.js 24 验证）。首次构建需要访问 Maven Central 和 npm。IDEA 中导入根目录 `pom.xml` 即可加载三个 Maven 子模块。`backend` 应用组装运行时和持久化适配器，`backend/persistence` 依赖 `agent-runtime` 提供的 Saver 契约。

终端一，准备本机 PostgreSQL 数据库 `runtime_impl` 及可在该库建表的账号。后端启动时由 Flyway 创建会话表。配置数据库和模型后，从工程根目录启动：

```powershell
$env:CHAT_DB_URL = "jdbc:postgresql://127.0.0.1:5432/runtime_impl"
$env:CHAT_DB_USER = "runtime_impl"
$env:CHAT_DB_PASSWORD = "你的数据库密码"
$env:AI_API_KEY = "你的真实模型密钥"
$env:AI_MODEL = "模型服务提供的模型名称"
# 可选：Responses API 根地址，不带 /responses。
$env:AI_BASE_URL = "https://api.openai.com/v1"
.\mvnw.cmd -pl backend -am -DskipTests package
java -jar backend/target/runtime-impl-backend-0.0.1-SNAPSHOT.jar
```

终端二，从根目录启动前端：

```powershell
cd frontend
npm ci
npm run dev
```

访问 [对话工作台](http://127.0.0.1:5173)。Vite 将 `/api` 代理到 `http://127.0.0.1:8080`。

没有配置模型时，也可以直接启动后端和前端。页面会列出缺失变量并禁用发送；配置后重启后端，再点击“重新检查连接”。生产代码没有演示模型、预设聊天记录或假工具结果。

| 环境变量 | 用途 |
| --- | --- |
| `AI_API_KEY` | 真实模型服务密钥，仅保存在后端 |
| `AI_MODEL` | 模型名称，需支持 Responses API 的流式输出与函数工具调用 |
| `AI_BASE_URL` | 可选，默认 `https://api.openai.com/v1` |
| `CHAT_DB_URL` | PostgreSQL JDBC URL，默认 `jdbc:postgresql://127.0.0.1:5432/runtime_impl` |
| `CHAT_DB_USER`、`CHAT_DB_PASSWORD` | 数据库账号与密码，默认账号 `runtime_impl` |
| `AGENT_MAX_ITERATIONS` | 可选，每次请求最多调用模型的次数，默认 10 |

配置齐全表示可以发起模型请求，并不表示已对上游执行健康探测。密钥不放入前端环境变量，也不通过 API 返回。

默认模型接入只使用 Responses API，不回退到 Chat Completions。使用 OpenRouter 时，将 `AI_BASE_URL` 设为 `https://openrouter.ai/api/v1`，并配置 OpenRouter 的密钥和支持流式函数调用的模型。会话历史由后端管理，不依赖供应商保存会话。浏览器仍使用本工程的 `POST /api/chat/stream`。

## 已实现的交互

- 新建、选择会话；相同 `threadId` 延续服务端记忆，不同会话相互隔离。
- Enter 发送，Shift+Enter 换行，兼容中文输入法；生成中可停止。
- 直接消费模型的增量响应，逐轮展示文本和工具执行过程。
- 工具条目内联于回复，展开查看参数、真实结果、错误与耗时；跨轮复用调用 ID 不会覆盖前一轮。
- Markdown 安全渲染、复制回复、向上阅读时暂停自动跟随、移动端会话侧栏。
- 配置缺失、后端不可达、模型失败、断流和轮次限制均有明确状态。

基础工具为 `calculate`（四则运算）和 `currentTime`（指定 IANA 时区的真实当前时间）。例如“先计算 (18 + 24) × 3，再查询北京时间”可以触发多轮工具调用；具体是否调用及调用顺序由真实模型决定。

## API

| 方法与路径 | 用途 |
| --- | --- |
| `GET /api/config` | 返回配置是否齐全、模型名、缺失变量和工具列表，不返回密钥 |
| `POST /api/chat/stream` | POST SSE 对话流 |
| `GET /api/conversations` | 最近 50 个已保存会话的标题与 ID |
| `GET /api/conversations/{threadId}` | 读取已保存的正文、工具卡和最终状态 |
| `DELETE /api/conversations/{threadId}` | 删除指定会话及其历史；正在执行时返回 409 |

流式对话请求格式：

```json
{"threadId":"my-session","message":"帮我计算 18 + 24"}
```

`threadId` 仅允许字母、数字、下划线和短横线，最长 100 字符；消息须非空白，最长 16000 字符。非法参数返回 400，未配置模型返回 503，错误 JSON 为 `{ "code": "...", "message": "..." }`。

SSE 事件包括 `STARTED`、`MODEL_STARTED`、`TEXT_DELTA`、`MODEL_COMPLETED`、`TOOL_STARTED`、`TOOL_COMPLETED`、`COMPLETED` 和 `ERROR`。流开始后的失败通过 `ERROR` 终止事件传达。完整字段与语义见 [API 契约](docs/superpowers/specs/2026-12-04-chat-api-contract.md)。

## ReAct 运行时

单独使用运行时时，引入 `com.metricplatform:agent-runtime:0.0.1-SNAPSHOT`，传入 Spring AI 的 `ChatModel` 和 Saver 即可创建 Agent。

```java
Saver saver = new MemorySaver();
ReactAgent agent = ReactAgent.builder()
        .name("assistant")
        .model(chatModel)
        .saver(saver)
        .tools(yourTools)
        .maxIterations(10)
        .build();

Flux<AgentEvent> events = agent.stream("你的问题", "session-1");
```

`Saver` 和 `MemorySaver` 位于 `com.metricplatform.runtimeimpl.persistence`。复用同一 Saver 和 `threadId` 即可续聊，即使重新构建 Agent 也能读取历史。每个 `MemorySaver` 实例有独立的历史，进程退出后数据消失。`agent.clearMemory(threadId)` 可删除指定会话。原有的 `.store(conversationStore)` 入口仍可使用。

Web 应用默认使用 PostgreSQL Saver，沿用原有会话表。需要内存模式时，设置 `SPRING_PROFILES_ACTIVE=memory` 启动后端即可，无需运行 PostgreSQL。也可以在 Spring 中注册自己的 `Saver` Bean，流式执行、历史列表、详情、删除和启动恢复都会使用它。自定义 Saver 无需数据库时，可同时启用 `memory` profile。

运行时类型位于 `com.metricplatform.runtimeimpl.agent`。工具支持 Spring AI `ToolCallback` 和带 `@Tool` 方法的对象。`stream()` 是唯一对话入口，发布正文增量、工具事件和最终状态。

每次模型调用计一轮。工具请求只有在整轮聚合、调用协议和模型停止原因校验后才执行；截断、过滤或无效响应不会执行工具。工具执行错误回填给模型，由模型决定恢复方式。达到上限时以 `ITERATION_LIMIT` 终止，不伪造答案。

使用默认 PostgreSQL Saver 时，重启后侧栏仍可打开原会话，旧正文和工具结果用于续问；已完成的工具不会重跑。未保存的流式片段不保证恢复，未确认的工具结果不会补跑。同一会话已有活动 Run 时，不接收第二条提问。保持单实例、本地单用户部署，不把无登录的历史接口暴露到公网。`returnDirect`、`requiresConfirmation`、Hooks、结构化输出和跨会话长期记忆不在当前范围。

### 持久化分层

`backend/persistence` 下的 `entity` 使用 MyBatis-Plus `@TableName` / `@TableId` 映射会话、Run 和消息表。`mapper` 按表继承 `BaseMapper`，`service` 按表继承 `ServiceImpl`，普通查询和条件更新用 Lambda Wrapper。PostgreSQL 原子创建、行锁保留显式 Mapper SQL；跨表事务仍由 `ConversationStore` 的实现负责。

## 构建与验证

```powershell
# 只构建运行时 JAR 并执行其单测
.\mvnw.cmd -pl backend/agent-runtime clean verify

# 根目录：构建所有 Maven 模块，输出 backend/target/runtime-impl-backend-0.0.1-SNAPSHOT.jar
.\mvnw.cmd clean verify

# frontend 目录：前端测试与生产构建
npm test
npm run build
```

前端产物位于 `frontend/dist`。生产部署时应由 Web 服务器提供静态文件，并将同源 `/api` 转发至后端；开发用 Vite 服务不代替生产部署。

后端集成测试使用临时的真实 PostgreSQL（由测试启动，不使用开发数据库）。测试使用确定性模型替身和仅在测试中启动的 OpenAI 协议服务，实际经过 Spring AI Responses 适配器、HTTP SSE 和真实工具回调。真实 HTTP 测试在上游暂停时断言客户端已经收到文本增量，并覆盖碎片化工具参数。外部真实模型的工具选择效果需配置供应商后验证，不使用测试结果冒充真实模型联通。
