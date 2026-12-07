# 在对话中使用 Skill

实现参考 [Spring AI Alibaba 的 Skills 教程](https://www.java2ai.com/docs/frameworks/agent-framework/tutorials/skills/)及 [v2.1.0.1 源码](https://github.com/alibaba/spring-ai-alibaba/tree/v2.1.0.1/spring-ai-alibaba-agent-framework/src/main/java/com/alibaba/cloud/ai/graph/agent/hook/skills)：先提供名称和描述，由模型调用 `read_skill` 获取选中技能的正文，再按指令配合现有工具完成任务。

## 放置技能

默认扫描服务进程工作目录下的 `skills/`，每个直接子目录代表一个技能：

```text
skills/
└── source-review/
    └── SKILL.md
```

`SKILL.md` 使用 UTF-8，文件开头是 YAML 元数据，随后是 Markdown 指令：

```markdown
---
name: source-review
description: 用户要求审查仓库源码、查找代码问题或评估改动影响时使用。
---
# 源码审查

1. 确认用户提供了仓库与分支，缺少时先询问。
2. 使用 git_list、git_search 定位代码，用 git_read 读取相关实现。
3. 只报告有代码证据的问题，每项写明影响、文件路径和行号。
4. 信息不足时说明尚需检查的内容，不编造运行或测试结果。
5. 用户只要求审查时，不编辑或提交文件。
```

可复制的样例在 [examples/skills/source-review/SKILL.md](../examples/skills/source-review/SKILL.md)。`name` 是 `read_skill` 使用的唯一标识，名称和描述都必须是非空字符串；描述应明确何时使用。支持 YAML 引号、多行描述、CRLF 和 UTF-8 BOM。其他元数据可保留，但不改变工具权限或调度。

## 配置目录

在 [application.properties](../backend/app/src/main/resources/application.properties) 中设置技能目录的默认值：

```properties
app.chat.skills.directory=${AGENT_SKILLS_DIRECTORY:E:/agent-skills}
```

或者在启动服务的 PowerShell 会话中设置环境变量：

```powershell
$env:AGENT_SKILLS_DIRECTORY = 'E:\agent-skills'
```

尝试仓库自带样例时，将目录设置为 `E:/IdeaProjects/agent-root/agent/examples/skills`。相对路径以 Java 进程工作目录为准，Maven 模块、IDE 和 JAR 启动时的工作目录可能不同；需要固定位置时使用绝对路径。`~` 不做用户目录展开。

应用启动时读取各 SKILL.md 并解析元数据，注册表只保存名称、描述和路径。新增、移除技能或修改名称/描述后需要重启；每次 `read_skill` 调用会重新读取选中文件，将正文交给模型。这里的按需加载指模型上下文中的渐进披露，启动扫描仍会读取文件。根目录不存在时技能目录为空，不影响普通对话；错误 YAML、缺少必填字段、重名或文件读取失败会阻止初始化，错误中包含相应文件路径。

## 对话过程

用户发送“请使用 source-review 技能审查 team/project 仓库的 main 分支”或与技能描述相符的需求后：

1. 模型先看到名称、描述和 SKILL.md 路径，不会收到全部技能正文。
2. 模型选择技能并调用 `read_skill({"skill_name":"source-review"})`。
3. 工具返回去掉 YAML 头部的完整 Markdown 正文，模型按技能指引选择工具。

普通聊天从首轮起提供已注册的业务工具。Skill 描述任务流程，读取正文前后使用同一份业务工具清单。

| 技能 | 任务中使用的工具 |
| --- | --- |
| `dbt-asset-discovery` | 用 `git_branches`、`git_list`、`git_search`、`git_read` 盘点指定分支中的数据集、指标和字段，解释已有定义。 |
| `dbt-metric-query` | 已发布指标用 `query_metrics`，按生效构建将 Git YAML 中的维度路径转成 `optionId`。明细与自定义查询依据模型 SQL、YAML 和物理别名生成只读 SQL，用 `query_sql` 提交。 |
| `dbt-model-development`、`metricflow-metric-development` | 同样的四个 Git 只读工具，以及 `git_begin_edit`、`git_edit`、`git_diff`、`git_discard`、`git_commit`。仅在用户明确要求提交时使用 `git_commit`。 |
| `dbt-metric-analysis` | 分析已有结果时直接使用数据，需要取数时读取 `dbt-metric-query`。 |
| `source-review` 样例 | 四个 Git 只读工具。 |

是否使用技能由模型根据任务判断，不是服务端关键词匹配。未知名称作为工具错误回执返回，模型可以改用正确名称继续。`read_skill` 与其他工具一样产生事件并保存调用/回执；恢复会话时技能目录不会重复，另一个会话不会继承已经读取的正文。旧正文可能被历史摘要压缩，模型可重新读取。

技能目录由 `SkillsInterceptor` 在每次模型调用时从 Registry 获取，并追加到本次请求的系统指令中，不写入会话消息或 checkpoint。工具执行与状态保存使用原始会话消息，因此工具轮次也不会把目录带回历史。摘要通过 `ModelHook.beforeModel` 估算工作消息和工具定义，不执行拦截链，因此临时技能目录不计入摘要阈值，也不会进入摘要输入。旧版 checkpoint 中带 `skillCatalog` 标记的系统消息在恢复时移除。

这里每次读取的是 Registry 当前的元数据列表，不是每次重新扫描磁盘；文件目录的启动加载规则保持不变。

本次支持本地 SKILL.md 指令加载，不提供 classpath 来源、热加载、技能专用动态工具、Shell/Python 执行或本地 `references/` 附属文件读取。技能只能使用已注册工具，安装技能本身不会增加这些执行能力。部署者应将技能目录作为受管理的服务配置。

## 验证

```powershell
mvn -q -pl backend/app -am test '-Dtest=*Test,*IT' '-Dsurefire.failIfNoSpecifiedTests=false'
```

Skill 测试使用临时目录及可控模型响应，验证文件解析、按需正文加载、工具回执、多轮恢复、摘要和会话隔离；数据库集成测试使用 Testcontainers。测试不需要真实模型密钥。
