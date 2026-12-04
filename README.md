# runtime-impl

本地 ReAct Agent 对话工程：Spring Boot / Spring AI 服务端与 React 对话工作台分开组织。推理、工具执行和结果回填由本地代码控制，不依赖 Spring AI Alibaba 或 Graph。

## 目录

```text
runtime-impl/
├── pom.xml                 # Maven 聚合工程与依赖版本管理
├── mvnw / mvnw.cmd          # Maven Wrapper 3.9.16
├── backend/
│   ├── pom.xml              # Spring Boot 4.2.0 / Spring AI 2.1.0
│   └── src/
│       ├── main/java/com/metricplatform/runtimeimpl/
│       │   ├── agent/       # ReAct 循环、记忆、状态与流式事件
│       │   ├── api/         # 同步/SSE API、输入校验与基础工具
│       │   └── config/      # 服务端真实模型配置
│       └── test/            # Agent 行为和真实 HTTP 协议测试
├── frontend/
│   ├── package.json         # React 19 / TypeScript / Vite
│   └── src/                 # 对话 UI、SSE 客户端和状态测试
└── docs/superpowers/         # 设计、API 契约与验证计划
```

## 本地启动

需要 JDK 17 或更高版本、Node.js 22.12+（本次使用 Node.js 24 验证）。首次构建需要访问 Maven Central 和 npm。IDEA 中导入根目录 `pom.xml`，`backend` 会被识别为 Maven 子模块。

终端一，在根目录配置真实模型并启动后端：

```powershell
$env:AI_API_KEY = "你的真实模型密钥"
$env:AI_MODEL = "模型服务提供的模型名称"
# 可选：Responses API 根地址，不带 /responses。
$env:AI_BASE_URL = "https://api.openai.com/v1"
.\mvnw.cmd -pl backend spring-boot:run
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
| `POST /api/chat` | 同步对话 |
| `POST /api/chat/stream` | POST SSE 对话流 |
| `DELETE /api/conversations/{threadId}` | 清空指定会话的服务端消息记忆 |

两个 POST 接口的请求格式一致：

```json
{"threadId":"my-session","message":"帮我计算 18 + 24"}
```

`threadId` 仅允许字母、数字、下划线和短横线，最长 100 字符；消息须非空白，最长 16000 字符。非法参数返回 400，未配置模型返回 503，同步上游失败返回 502，错误 JSON 为 `{ "code": "...", "message": "..." }`。

SSE 事件包括 `STARTED`、`MODEL_STARTED`、`TEXT_DELTA`、`MODEL_COMPLETED`、`TOOL_STARTED`、`TOOL_COMPLETED`、`COMPLETED` 和 `ERROR`。流开始后的失败通过 `ERROR` 终止事件传达。完整字段与语义见 [API 契约](docs/superpowers/specs/2026-12-04-chat-api-contract.md)。

## ReAct 运行时

```java
ReactAgent agent = ReactAgent.builder()
        .name("assistant")
        .model(chatModel)
        .tools(yourTools)
        .maxIterations(10)
        .build();

AssistantMessage answer = agent.call("你的问题", "session-1");
AgentExecutionResult result = agent.invoke("你的问题", "session-1");
Flux<AgentEvent> events = agent.stream("你的问题", "session-1");
agent.clearMemory("session-1");
```

运行时类型位于 `com.metricplatform.runtimeimpl.agent`。工具支持 Spring AI `ToolCallback` 和带 `@Tool` 方法的对象。`call()` 返回最终回答；`invoke()` 返回消息轨迹、轮次及状态；`stream()` 发布真实文本和工具事件。

每次模型调用计一轮。工具请求只有在整轮聚合、调用协议和模型停止原因校验后才执行；截断、过滤或无效响应不会执行工具。工具执行错误回填给模型，由模型决定恢复方式。达到上限时 `invoke()` 返回 `ITERATION_LIMIT`，`call()` 抛出含状态的 `AgentExecutionException`，流式请求以对应状态终止，不伪造答案。

会话记忆只存在当前 Agent 实例中，未持久化且不自动裁剪。清理历史会保留对应会话锁，防止并发请求分裂历史。取消会停止等待中的模型请求；已经完成的工具不会被撤销，其记录会保存。`returnDirect`、`requiresConfirmation`、Hooks、结构化输出及持久化不在当前范围。

## 构建与验证

```powershell
# 根目录：构建所有 Maven 模块，输出 backend/target/runtime-impl-backend-0.0.1-SNAPSHOT.jar
.\mvnw.cmd clean verify

# frontend 目录：前端测试与生产构建
npm test
npm run build
```

前端产物位于 `frontend/dist`。生产部署时应由 Web 服务器提供静态文件，并将同源 `/api` 转发至后端；开发用 Vite 服务不代替生产部署。

测试使用确定性模型替身和仅在测试中启动的 OpenAI 协议服务，实际经过 Spring AI Responses 适配器、HTTP SSE 和真实工具回调。真实 HTTP 测试在上游暂停时断言客户端已经收到文本增量，并覆盖碎片化工具参数。外部真实模型的工具选择效果需配置供应商后验证，不使用测试结果冒充真实模型联通。
