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

## Git 仓库访问

所有会话使用启动时配置的 GitHub 仓库和分支。后端通过 Java HTTP 客户端读取分支头，按提交 SHA 下载并缓存源码 ZIP。同一轮的目录、文本搜索和按行读取共用该快照。下一轮再次查询远端分支头，相同提交复用缓存。普通对话无需配置仓库。

工具的目录浏览、文本搜索和按行读取参考了 [Code Explorer MCP](https://github.com/matpb/code-explorer-mcp)。首次使用某个提交时需要下载完整源码归档。压缩包上限为 64 MiB，展开内容合计上限为 256 MiB，条目上限为 50,000。内容查询支持 UTF-8 普通文件。

| 环境变量 | 用途 |
| --- | --- |
| `CHAT_GIT_REPOSITORY` | GitHub 仓库地址，例如 `https://github.com/823338779/metric_store.git`。 |
| `CHAT_GIT_BRANCH` | 已有分支的短名称，例如 `master`。 |
| `CHAT_GIT_CACHE` | 按仓库和提交存放源码归档的本地目录，默认为 `./data/git-cache`。 |
| `CHAT_GITHUB_TOKEN` | 可选的只读访问令牌。公共仓库可匿名读取；私有仓库使用有 Contents 读取权限的令牌。 |
| `CHAT_GITHUB_API_URL` | GitHub REST API 的根地址，默认 `https://api.github.com`。 |

在 PowerShell 中从产品根目录启动后端，例如：

```powershell
$env:CHAT_GIT_REPOSITORY = 'https://github.com/823338779/metric_store.git'
$env:CHAT_GIT_BRANCH = 'master'
java -jar backend/app/target/react-agent-chat-0.1.0.jar
```

| 工具 | 输入 | 用法 |
| --- | --- | --- |
| `git_list` | 可选 `path`、`offset` | 省略路径列根目录。列出直接子项，根据回执继续翻页。 |
| `git_search` | `query`，可选 `target`、`path`、`offset` | 默认搜索文本内容；用 `target=path` 按路径片段定位文件。 |
| `git_read` | `path`，可选 `startLine`、`endLine` | 按行读取文本，两端均包含。`lines` 的每项包含从 1 开始的原始行号 `line` 和该行原文 `text`。 |

路径相对于仓库根目录。成功回执包含 `branch`、`commitSha` 和 `data`。搜索无命中时返回空的 `matches`；目录和搜索分页使用 `nextOffset`。文件读取返回原文、实际行范围、`totalLines` 和下一行 `nextLine`。失败回执带 `code` 和 `message`。例如问“这个仓库中支付客单价如何计算？请给出文件和行号”，即可在前端展开工具记录，核对模型实际引用的版本和源码。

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

本地工具位于 `backend/app/src/main/java/dev/tool/`。无状态工具实现 `ToolCallback` 并用 `@Component` 注册。三个 Git 回调在每轮 `ChatService.send` 中创建，共享该轮的快照。`AgentConfiguration` 装配模型和 Skill Hook。

同一会话可以使用以下项目技能。核对 dbt 源码时，建模技能指导 Agent 验证模型粒度、依赖和指标口径。

| 技能 | 示例请求 |
| --- | --- |
| `dbt-modeling` | “从专用分支的 dbt 模型里核对销售额的计算逻辑。” |
| `session-summarize` | “总结本次对话里值得长期保留的偏好，列出候选。” |
| `storage-classify` | “帮我区分这些内容里哪些是个人偏好，哪些是业务规则。” |
| `memory-organization` | “检查已保存的偏好，列出重复或冲突的条目。” |
| `meeting-notes` | “把这段讨论整理为会议纪要。” |

总结和整理记忆时先给出候选或建议，由用户指定要保存或修改的条目。Git 工具的启动参数见上文「Git 仓库访问」。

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
