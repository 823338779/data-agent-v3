# 对话手记

基于 Spring AI Alibaba 1.1.2.2 的单用户、多会话 ReactAgent 工程。后端使用 Java 21、Spring Boot 3.5 和 PostgreSQL 16，前端使用 React 19 与 Vite。页面支持新建会话、切换历史、发送消息和显示 Markdown 回复。

## 本地启动

需要 Java 21、Maven 3.9、Node.js 22.12 或更新版本、Docker Compose 和 Ollama。默认使用本机 Ollama 上支持工具调用的 `qwen3.5:9b`，无需 API Key。先用 `ollama list` 确认模型已安装。模型缺失时执行 `ollama pull qwen3.5:9b`，服务尚未运行时先启动 Ollama。

在 **PowerShell 7** 中，从工程根目录执行以下命令。首次设置的数据库密码需要自行保存，后续连接已有数据卷时使用相同密码。

```powershell
$env:CHAT_DB_PASSWORD = Read-Host '本项目 PostgreSQL 密码' -MaskInput
docker compose up -d --wait
mvn -f backend/pom.xml -B package
java -jar backend/target/react-agent-chat-0.1.0.jar
```

在第二个终端，从工程根目录启动前端。

```powershell
npm --prefix frontend ci
npm --prefix frontend run dev
```

打开 [本地聊天页](http://127.0.0.1:5186)。Vite 将 `/api` 转发给本地 8086 端口。停止两个应用可在各自终端按 Ctrl+C，再运行 `docker compose stop` 停止 PostgreSQL。数据库使用命名卷保存会话。

## 试用

| 输入 | 可观察的行为 |
| --- | --- |
| 在会话 A 发送“这次的项目代号是云杉”，重启后端，再问“项目代号是什么？” | 历史记录可见，模型可从 A 的检查点恢复上下文。在新会话 B 中提问时使用 B 的独立上下文。 |
| “东京现在几点？” | Agent 可调用 Java 工具 `current_time`，获取 `Asia/Tokyo` 的日期、当地时间和偏移量。 |
| “整理会议纪要：周三发布，小林负责回归测试，周二完成。” | Agent 可调用 `read_skill` 读取会议纪要规范，并按决定事项、负责人和待办整理。 |

## 模型与数据库配置

| 环境变量 | 用途 |
| --- | --- |
| `CHAT_MODEL_API_KEY` | 默认值 `ollama` 是本地连接的占位值。切换到需要认证的服务时设置实际密钥。 |
| `CHAT_MODEL_BASE_URL` | OpenAI 兼容服务地址，默认 `http://127.0.0.1:11434`。客户端追加 `/v1/chat/completions`。 |
| `CHAT_MODEL_NAME` | 模型标识，默认 `qwen3.5:9b`。切换时选择支持工具调用的模型。 |
| `CHAT_DB_URL`、`CHAT_DB_USER`、`CHAT_DB_PASSWORD` | 后端数据库配置。默认地址为 `jdbc:postgresql://127.0.0.1:15486/react_chat`，用户为 `react_chat`。 |
| `CHAT_SKILLS_DIR` | 项目技能根目录，默认从进程工作目录读取 `./skills`。通过 IDEA 启动时，将工作目录设为工程根目录或指定此变量的绝对路径。 |

## 运行与持久化

每个会话的 UUID 是框架的 `threadId`。后端锁定对应的 PostgreSQL 会话行，加载上次提交的检查点。后端通过 `ReactAgent.stream(...).subscribe(...)` 订阅图输出，以 `AGENT_MODEL_STREAMING` 发送正文增量，以 `AGENT_TOOL_FINISHED` 发送工具结果。工具开始事件由工具拦截器发送。成功后，最终检查点、用户问题、回复和工具记录在同一事务中写入数据库。刷新后仍可查看成功轮次的工具记录。模型出错或服务中断时，本轮事务回滚。

接口均位于后端的 `/api/sessions` 路径下。

| 方法与路径 | 作用 |
| --- | --- |
| `GET /api/sessions` | 按最近活动列出会话。 |
| `POST /api/sessions` | 创建空会话，返回会话 ID。 |
| `GET /api/sessions/{id}/turns` | 按提交顺序读取该会话的问答。 |
| `POST /api/sessions/{id}/turns` | 提交 `{"requestId":"<UUID>","question":"东京现在几点？"}`，成功返回 `question` 与 `answer`。 |
| `POST /api/sessions/{id}/turns/stream` | 同样的 JSON 请求体，请求头使用 `Accept: text/event-stream`。服务器通过 UTF-8 SSE 返回命名事件。 |

后端使用 Spring MVC `SseEmitter` 发送事件，Agent 在应用任务线程池执行。前端用 `fetch` 提交 POST 并读取响应流。每个事件通过 `event:` 指定类型，`data:` 携带 JSON 编码的载荷，以空行结束。例如，下面的事件会向当前回复追加“你好”。

```text
event: delta
data: "你好"

```

流内的 `delta` 携带新增正文。每次工具调用通过相同的 `id` 关联两条 `tool` 事件，状态从 `running` 变为 `success` 或 `failed`。`done` 在数据库提交后返回最终的 `question`、`answer` 和 `tools`。已开始发送内容时遇到异常，以 `error` 结束；在 `done` 前断开连接，可使用原请求标识重试。已提交的请求重试时直接返回 `done`，其中包含历史工具记录。旧版本已保存的轮次返回空工具列表。

同一请求标识与相同内容重试会返回已提交的回复。并发写入同一会话或复用标识发送不同内容时返回 409。单次消息上限为 16000 个 Java 字符。服务默认只监听本机回环地址。

## 扩展 Tool 和 Skill

时间工具在 `backend/src/main/java/dev/reactchat/AgentRuntime.java` 中通过 `FunctionToolCallback` 注册。添加新工具时声明输入类型、工具名与用途，并传给 `ReactAgent.builder().tools(...)`。

项目内置技能位于 `skills/meeting-notes/SKILL.md`。新增技能时创建 `skills/<技能名>/SKILL.md`，在 YAML 文件头填写 `name`、`description`，正文编写操作规范。重启服务后，`FileSystemSkillRegistry` 发现技能，`SkillsAgentHook` 将技能摘要提供给模型，模型按需读取完整正文。[框架 Agents 教程](https://www.java2ai.com/docs/1.x/frameworks/agent-framework/tutorials/agents/) · [Skills 教程](https://www.java2ai.com/docs/1.x/frameworks/agent-framework/tutorials/skills/)

## 验证

从工程根目录执行以下命令。端到端测试需要 Python 3.10+ 标准库和运行中的 Docker，会临时创建独立 PostgreSQL 容器、启动两次后端 JVM，并使用本地模型协议替身。测试无需真实密钥。

```powershell
mvn -f backend/pom.xml -B clean package
python -B tests/test_chat.py
npm --prefix frontend ci
node --test frontend/test/turn-stream.test.mjs
npm --prefix frontend run build
```

测试覆盖客户端首段到达时间、工具开始与结束事件、技能加载、流中断回滚、请求幂等、重启恢复和会话隔离。
