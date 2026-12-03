# 对话手记

基于 Spring AI Alibaba 1.1.2.2 的单用户、多会话 ReactAgent 工程。后端使用 Java 21、Spring Boot 3.5 和嵌入式 H2 文件数据库，前端使用 React 19 与 Vite。页面支持新建会话、切换历史、发送消息和显示 Markdown 回复。

## 本地启动

需要 Java 21、Maven 3.9 和 Node.js 22.12 或更新版本。启动前，在工程根目录的 `config/application.properties` 中设置 `chat.model.name`，或通过环境变量 `CHAT_MODEL_NAME` 指定支持工具调用的模型。使用远程服务时，一并配置服务地址和密钥。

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
| `CHAT_MODEL_NAME` | 指定支持工具调用的模型。也可在本机配置文件中设置 `chat.model.name`。 |
| `CHAT_CONTEXT_WINDOW` | 模型的总上下文窗口，单位为 token。设置后启用历史压缩和输出预算。 |
| `CHAT_CONTEXT_COMPRESSION_THRESHOLD` | 开始压缩工作历史的估算 token 数，默认 196608。 |
| `CHAT_CONTEXT_MAX_OUTPUT_TOKENS` | 单次模型请求的输出上限，默认 32768 token，包含推理。 |
| `CHAT_CONTEXT_SUMMARY_MAX_TOKENS` | 单次摘要请求的输出上限，默认 4096 token，同时受单次模型输出上限约束。 |
| `CHAT_DB_URL` | H2 JDBC URL。默认 `jdbc:h2:file:./data/react-chat;DB_CLOSE_ON_EXIT=FALSE;WRITE_DELAY=0`。可使用绝对路径固定文件位置。 |
| `CHAT_DB_USER`、`CHAT_DB_PASSWORD` | 默认用户为 `sa`，密码为空。 |
| `CHAT_SKILLS_DIR` | 项目技能根目录，默认从进程工作目录读取 `./skills`。通过 IDEA 启动时，将工作目录设为工程根目录或指定此变量的绝对路径。 |

从工程根目录启动时，可在 `config/application.properties` 中把模型名和预算一起配置。例如：

```properties
chat.model.name=nvidia/nemotron-3-ultra-550b-a55b:free
chat.context.window=1000000
chat.context.compression-threshold=750000
chat.context.max-output-tokens=65536
chat.context.summary-max-tokens=4096
```

切换模型时，按服务端支持的窗口和输出上限调整这些值，重启后端生效。压缩阈值和输出上限之和须小于总窗口，为系统提示、工具定义和估算偏差留出空间。达到压缩阈值时，后端将较早的消息分批摘要，保留当前问题和近期工具调用与回执。摘要随成功回复写入检查点；完整聊天记录仍可查看。

## 在沙箱中生成 Word 和 PPT

在运行后端的机器上启动 Docker（Linux 容器模式），从 `react-agent-chat` 根目录构建文档镜像。后端进程需要能执行 `docker run`。普通聊天可以独立运行。

```powershell
docker build -t react-chat-office:1 ./sandbox
```

在聊天页输入“把这段讨论整理成可下载的 Word 会议纪要：周三发布，小林负责周二完成回归测试”，或“生成一份项目启动会 PPT，含封面、目标、分工和计划”。回复完成后点击文件名下载。Word 包含可编辑的标题和正文，PPT 包含封面，每个章节生成一张可编辑的内容页。

`generate_office` 将模型整理的标题、章节和段落交给一次性容器。容器使用非特权用户、只读文件系统，关闭网络，没有宿主目录挂载。生成成功后，后端将文件与本轮回复在同一个 H2 事务中保存。从历史会话也能下载。API 客户端可从成功工具记录的 `result` 中解析 `filename` 和 `url`，用 GET 下载。设计参考 [Spring AI Alibaba 执行型 Sandbox](https://www.java2ai.com/docs/1.x/frameworks/agent-framework/advanced/sandbox)。

## Git 仓库访问

在对话中指定 Gitea 仓库地址和分支名，例如“查看 `agent-admin/metrics` 的 `main` 分支，列出根目录”。模型在每次目录、搜索或读取工具调用中传入 `repository` 和 `branch`。仓库支持 `owner/repo`、该实例的 HTTP(S) 地址及 `git@主机:owner/repo.git`。缺少仓库或分支时，工具返回 `MISSING_REMOTE_INFO` 和 `missingFields`，模型据此向用户追问。

同一轮可查询多个仓库或分支，每个仓库与分支组合独立固定到首次查询的提交。目录元数据在本轮内复用，文件正文仅在内存中处理。会话历史照常保存工具返回的片段。

列目录和按文件名搜索通过 Gitea 的 Git Trees API 查询目录；按行读取通过 raw API 按提交 SHA 获取目标文件并提取所需行。内容搜索逐个检查指定范围内的文件，支持 UTF-8 普通文本和字面匹配。大仓库建议用 `path` 限定目录或文件，减少请求数。工具的接口设计参考了 [Code Explorer MCP](https://github.com/matpb/code-explorer-mcp)。

| 环境变量 | 用途 |
| --- | --- |
| `CHAT_GITEA_TOKEN` | 可选的只读访问令牌。公共仓库可匿名读取；私有仓库使用有 read:repository 权限的令牌。 |
| `CHAT_GITEA_API_URL` | Gitea REST API 的根地址，默认 `http://127.0.0.1:3000/api/v1`。 |

问“`agent-admin/metrics` 有哪些分支？”时，助手调用 `git_branches`，只需 `repository`。浏览目录、搜索和读取文件时再指定 `branch`。

| 工具 | 其他输入 | 用法 |
| --- | --- | --- |
| `git_branches` | 可选 `page` | 返回 `data.branches` 中的分支名。默认第 1 页，存在 `data.nextPage` 时按其续查。 |
| `git_list` | 可选 `path`、`offset` | 省略路径列根目录。列出直接子项，根据回执继续翻页。 |
| `git_search` | `query`，可选 `target`、`path`、`offset` | 默认搜索文本内容；用 `target=path` 按路径片段定位文件。 |
| `git_read` | `path`，可选 `startLine`、`endLine` | 按行读取文本，两端均包含。`lines` 的每项包含从 1 开始的原始行号 `line` 和该行原文 `text`。 |

路径相对于仓库根目录。目录、搜索和文件读取的成功回执包含 `repository`、`branch`、`commitSha` 和 `data`。搜索无命中时返回空的 `matches`；目录和搜索分页使用 `nextOffset`。文件读取返回原文、实际行范围、`totalLines` 和下一行 `nextLine`。失败回执带 `code` 和 `message`。例如问“这个仓库中支付客单价如何计算？请给出文件和行号”，即可在前端展开工具记录，核对模型实际引用的版本和源码。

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

本地工具位于 `backend/app/src/main/java/dev/tool/`。无状态工具实现 `ToolCallback` 并用 `@Component` 注册。三个 Git 回调在每轮 `ChatService.send` 中创建，按仓库和分支共享快照。`AgentConfiguration` 装配模型和 Skill Hook。

同一会话可以使用以下项目技能。核对 dbt 源码时，建模技能指导 Agent 验证模型粒度、依赖和指标口径。

| 技能 | 示例请求 |
| --- | --- |
| `dbt-modeling` | “从专用分支的 dbt 模型里核对销售额的计算逻辑。” |
| `session-summarize` | “总结本次对话里值得长期保留的偏好，列出候选。” |
| `storage-classify` | “帮我区分这些内容里哪些是个人偏好，哪些是业务规则。” |
| `memory-organization` | “检查已保存的偏好，列出重复或冲突的条目。” |
| `meeting-notes` | “把这段讨论整理为会议纪要。” |

总结和整理记忆时先给出候选或建议，由用户指定要保存或修改的条目。Git 工具的调用参数见上文「Git 仓库访问」。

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

构建上述 Office 镜像后，可以单独验证真实容器生成、下载、会话隔离和重启恢复。

```powershell
$env:CHAT_TEST_SANDBOX = '1'
python -B -m unittest discover -s tests -p test_office_sandbox.py
```
