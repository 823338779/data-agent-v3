# 对话手记

基于 Spring AI Alibaba 1.1.2.2 的单用户、多会话 ReactAgent 工程。后端使用 Java 21、Spring Boot 3.5 和嵌入式 H2 文件数据库，前端使用 React 19 与 Vite。页面支持新建会话、切换历史、发送消息和显示 Markdown 回复。

## 本地启动

需要 Java 21、Maven 3.9、Node.js 22.12 或更新版本，以及 Ollama。默认使用本机 Ollama 上支持工具调用的 `qwen3.5:9b`，无需 API Key。先用 `ollama list` 确认模型已安装。模型缺失时执行 `ollama pull qwen3.5:9b`，服务尚未运行时先启动 Ollama。

在 **PowerShell 7** 中，从工程根目录执行以下命令。后端会自动创建 H2 文件，无需另起数据库服务。

```powershell
mvn -f backend/pom.xml -B package
java -jar backend/app/target/react-agent-chat-0.1.0.jar
```

在第二个终端，从工程根目录启动前端。

```powershell
npm --prefix frontend ci
npm --prefix frontend run dev
```

打开 [本地聊天页](http://127.0.0.1:5186)。Vite 将 `/api` 转发给本地 8086 端口。后端把会话保存到工作目录下的 `data/react-chat.mv.db`。从相同工作目录重启即可继续之前的会话。通过 IDEA 启动时，将后端工作目录设为工程根目录。

## 试用

| 输入 | 可观察的行为 |
| --- | --- |
| 在会话 A 发送“这次的项目代号是云杉”，重启后端，再问“项目代号是什么？” | 历史记录可见，模型可从 A 的检查点恢复上下文。在新会话 B 中提问时使用 B 的独立上下文。 |
| “东京现在几点？” | Agent 可调用 Java 工具 `current_time`，获取 `Asia/Tokyo` 的日期、当地时间和偏移量。 |
| “2026-12-02 23:30（UTC−05:00）在东京是几点？” | `convert_time_zone` 将同一时间点换算为目标时区的当地时间。 |
| “2024 年 2 月 28 日到 3 月 1 日相隔几天？” | `days_between` 按日历日期计算天数，包含闰日。 |
| “计算 0.1 + 0.2。” | `calculate` 使用十进制数执行四则运算。 |
| “整理会议纪要：周三发布，小林负责回归测试，周二完成。” | Agent 可调用 `read_skill` 读取会议纪要规范，并按决定事项、负责人和待办整理。 |

## 模型与数据库配置

| 环境变量 | 用途 |
| --- | --- |
| `CHAT_MODEL_API_KEY` | 默认值 `ollama` 是本地连接的占位值。切换到需要认证的服务时设置实际密钥。 |
| `CHAT_MODEL_BASE_URL` | OpenAI 兼容服务地址，默认 `http://127.0.0.1:11434`。客户端追加 `/v1/chat/completions`。 |
| `CHAT_MODEL_NAME` | 模型标识，默认 `qwen3.5:9b`。切换时选择支持工具调用的模型。 |
| `CHAT_DB_URL` | H2 JDBC URL。默认 `jdbc:h2:file:./data/react-chat;DB_CLOSE_ON_EXIT=FALSE;WRITE_DELAY=0`。可使用绝对路径固定文件位置。 |
| `CHAT_DB_USER`、`CHAT_DB_PASSWORD` | 默认用户为 `sa`，密码为空。 |
| `CHAT_SKILLS_DIR` | 项目技能根目录，默认从进程工作目录读取 `./skills`。通过 IDEA 启动时，将工作目录设为工程根目录或指定此变量的绝对路径。 |

## 数据工具的启动配置

所有聊天会话使用同一组后端配置。平台查询读取指定环境的生效构建，Git 工具读写指定仓库中已经存在的专用分支。长期偏好保存在本机 H2 中，所有会话共享。

| 环境变量 | Spring Boot 启动参数 | 用途 |
| --- | --- | --- |
| `CHAT_PLATFORM_URL` | `--chat.platform.url` | 指标平台根地址，默认 `http://127.0.0.1:8090`。 |
| `CHAT_PLATFORM_ENVIRONMENT_ID` | `--chat.platform.environment-id` | 平台环境 UUID。 |
| `CHAT_PLATFORM_TOKEN` | `--chat.platform.token` | 该环境可用的只读 Bearer 令牌。建议通过环境变量传入。 |
| `CHAT_GIT_REPOSITORY` | `--chat.git.repository` | Git 远端地址或本地裸仓库的绝对路径。使用服务进程的 Git 凭据。 |
| `CHAT_GIT_BRANCH` | `--chat.git.branch` | 专用分支的短名称，服务进程须有该分支的推送权限。 |
| `CHAT_GIT_CACHE` | `--chat.git.cache` | 裸对象缓存路径，默认 `./data/git-cache`。 |

例如，在 PowerShell 中设置 `CHAT_PLATFORM_TOKEN` 后，从工程目录启动，替换示例环境、仓库和分支即可。未配置平台或 Git 时，聊天和长期记忆仍可使用，调用相应数据工具时会提示缺少配置。

```powershell
java -jar backend/app/target/react-agent-chat-0.1.0.jar `
  --chat.platform.url=http://127.0.0.1:8090 `
  --chat.platform.environment-id=00000000-0000-4000-8000-000000000001 `
  --chat.git.repository=https://git.example.org/analytics/models.git `
  --chat.git.branch=chat-modeling
```

| 对话请求 | 可调用的工具 |
| --- | --- |
| “记住我习惯用人民币”，之后在另一会话问“我保存了哪些偏好？” | `memory` 支持读取、追加、精确替换和删除。 |
| “我有哪些可用指标？销售额的定义、可用维度和源码是什么？” | `search_assets`、`search_metrics`、`get_metric_definition`、`list_metric_dimensions`、`read_resource_source`。 |
| “列出 models 目录，读出 orders.yml” | `list_directory`、`read_file` 返回专用分支的提交号，续页可读取同一版本。 |
| “把 orders.yml 里的订单模型描述改为‘已支付订单’” | `edit_model_files` 使用读取时的提交号，在 `models/` 下创建或精确替换 YAML，校验整批内容后推送一次。 |

Git 推送独立于本地聊天事务。推送后若聊天中断，可重新读取专用分支确认结果。

## 运行与持久化

`backend/pom.xml` 聚合两个独立职责的 Maven 子模块：

| 子模块 | 职责 |
| --- | --- |
| `backend/app` | Spring Boot 启动入口、Agent、Tool、Skill 和 HTTP/SSE 接口。 |
| `backend/persistence` | 使用 MyBatis-Plus Mapper 和 Lambda Wrapper 读写 H2，包含会话、轮次、工具记录及检查点的数据映射和建表脚本。 |

现有 H2 文件可以直接打开。数据库结构和检查点编码沿用原有格式。

每个会话的 UUID 是框架的 `threadId`。后端锁定 H2 中对应的会话行，加载上次提交的检查点。后端通过 `ReactAgent.stream(...).subscribe(...)` 订阅图输出，以 `AGENT_MODEL_STREAMING` 发送正文增量。工具拦截器在每次调用结束后记录并发送结果。成功后，最终检查点、用户问题、回复和工具记录在同一事务中写入数据库。刷新后仍可查看成功轮次的工具记录。模型出错或服务中断时，本轮事务回滚。

从 PostgreSQL 版本升级时，已有数据保留在原数据库。首次启动 H2 会创建空的会话库，旧记录需单独迁移。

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

流内的 `delta` 携带新增正文。每次工具调用结束后发送一条 `tool` 事件，包含调用 ID、名称、参数、结果和结束状态（`success` 或 `failed`）。`done` 在数据库提交后返回最终的 `question`、`answer` 和 `tools`。Agent 执行中出错时，仍连接的客户端会收到 `error`。客户端提前断开时，Agent 在后台继续执行。成功后可在历史中查看结果，也可使用原请求标识重试，已提交的请求会直接返回 `done`。

同一请求标识与相同内容重试会返回已提交的回复。并发写入同一会话或复用标识发送不同内容时返回 409。单次消息上限为 16000 个 Java 字符。服务默认只监听本机回环地址。

## 扩展 Tool 和 Skill

本地工具各自实现在 `backend/app/src/main/java/dev/tool/` 下。新增工具时实现 `ToolCallback` 并标注 `@Component`。工具在 `getToolDefinition()` 返回名称、描述和入参结构，在 `call(...)` 解析 JSON 并执行。Spring 通过组件扫描把工具加入 Agent 的工具列表。`AgentConfiguration` 集中装配模型和 Skill Hook。

同一会话可以使用以下项目技能。查询已部署指标时读取平台资产技能；核对或修改专用 Git 分支上的模型源文件时读取 dbt 建模技能。

| 技能 | 示例请求 |
| --- | --- |
| `asset-discovery` | “我有哪些可用指标？销售额的口径是什么？” |
| `dbt-modeling` | “从专用分支的 dbt 模型里核对销售额的计算逻辑。” |
| `session-summarize` | “总结本次对话里值得长期保留的偏好，列出候选。” |
| `storage-classify` | “帮我区分这些内容里哪些是个人偏好，哪些是业务规则。” |
| `memory-organization` | “检查已保存的偏好，列出重复或冲突的条目。” |
| `meeting-notes` | “把这段讨论整理为会议纪要。” |

总结和整理记忆时先给出候选或建议，由用户指定要保存或修改的条目。技能使用项目已有工具，平台和 Git 的启动参数见上文「数据工具的启动配置」。

新增技能时创建 `skills/<技能名>/SKILL.md`，在 YAML 文件头填写 `name`、`description`，正文编写操作规范。重启服务后，`FileSystemSkillRegistry` 发现技能，`SkillsAgentHook` 将技能摘要提供给模型，模型按需读取完整正文。[框架 Agents 教程](https://www.java2ai.com/docs/1.x/frameworks/agent-framework/tutorials/agents/) · [Skills 教程](https://www.java2ai.com/docs/1.x/frameworks/agent-framework/tutorials/skills/)

## 验证

从工程根目录执行以下命令。端到端测试使用 Python 3.10+ 标准库和本地模型协议替身，在临时目录创建 H2 文件并启动两次后端 JVM。测试无需 Docker 和真实密钥。

```powershell
mvn -f backend/pom.xml -B clean package
python -B -m unittest discover -s tests
npm --prefix frontend ci
node --test frontend/test/turn-stream.test.mjs
npm --prefix frontend run build
```

测试覆盖客户端首段到达时间、每次工具调用只推送一条最终记录、技能加载、上游断流回滚、客户端断开后入库、请求幂等、同一会话并发冲突、H2 文件重启恢复和会话隔离。
