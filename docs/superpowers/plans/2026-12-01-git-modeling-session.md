# Data Agent 远程 Git 建模会话实施计划

> **给执行者**：使用 `superpowers:subagent-driven-development`（推荐）或 `superpowers:executing-plans` 逐项执行。使用 `- [ ]` 勾选已验证的步骤。

**目标**　用户从所选远程分支创建建模任务，Agent 从任务分支识别 dbt 资产，每次完整的 YAML 修改都立即推送，并能从另一实例继续工作。

**架构**　Data Agent 的会话绑定持久化到 PostgreSQL，Git 提交保存模型版本。复用现有 Git 对象读取、工具分派和技能加载；远端写入通过可恢复的独立执行路径完成。当前产品同时承担浏览器登录与运行调度，任务 1 单独验证多副本前置条件，后续任务开发建模功能。

**技术栈**　Java 21、Spring Boot 4.1.0、MyBatis-Plus、PostgreSQL、系统 Git、SnakeYAML、React 19、TypeScript、Node 测试运行器。

**设计依据**　[远程 Git 建模会话设计](../specs/2026-12-01-git-modeling-session-design.md)。实施范围为 `data-agent/` 子仓库。以下路径及 Maven 命令相对此子仓库。

## 实施与验证记录

用户选择在现有工作区连续实施、最后统一评审。任务 1 至 6 的代码和自动化验证已完成，任务 7 的前端和后端构建已通过。以下步骤中保留了设计阶段建议的测试名和命令，实际测试覆盖按行为集中在以下入口。

| 验证范围 | 实际入口与观察 |
| --- | --- |
| 集群与持久化 | `ClusterSessionIntegrationTest` 启动两个应用，共享登录、CSRF 和 PostgreSQL。在 A 持有业务表读锁时启动 B，A 的活跃运行仍可继续。 |
| Git 来源与原文 | `ModelingSessionIntegrationTest`、`ModelingGitRepositoryTest` 验证起点、创建重试、超过 64 KiB 的分支表、分页跨提交、缓存重建和无共同祖先的历史。 |
| 批量修改与恢复 | `ModelFileEditsTest`、`GitEditRecoveryIntegrationTest` 验证单父提交、CRLF、链接与子模块拒写、重建相同 SHA、并发冲突、回执丢失、传输期间运行结束和按原调用展示回执。 |
| 资产识别 | `ModelingConversationIntegrationTest` 验证平台客户端零调用、跨文件解释比率，以及人工改写分母后重新读取。 |
| 构建 | `mvn clean verify` 共 146 项，145 项通过，1 项依赖外部平台的 `PlatformAssetStackTest` 按原配置跳过。前端 12 项测试通过，TypeScript 与 Vite 构建通过。 |

统一评审后补充了在途写入登记、历史写入回执、按脚本摘要跳过滚动启动 DDL、仓库绑定复核、分支创建冲突提示，以及大型分支目录的读取。远端核对期间保留原父提交与候选 SHA。发送进程退出后，若旧传输可能迟到，用户可在原会话发起新的实际修改，由同父版本比较决定哪笔写入送达。用例分别覆盖了旧候选与新候选获胜。实测中模型曾错误地将 `changes` 数组编码成字符串，编辑工具现会在参数错误回执中给出 JSON 结构示例。

### GitHub HTTPS 实测

使用本机授权的 Git 凭据助手，浏览器从公开仓库 `823338779/metric_store` 的 `dbt-dev`（`b9399b99`）创建任务分支 `agent/e77ede3d-99e7-4c83-8348-e330c6eedc24`。未配置指标平台令牌。

- 本地 `qwen3.5:9b` 从 `models/semantic/metrics.yml` 读到了 `average_order_value`。开放式创建请求未能一次完成；给出结构化调用参数后，模型通过 `edit_model_files` 创建两个 YAML，单笔提交 `e65a9caa`。
- 换副本后，模型读取了新指标，部分替换调用参数无效，另一次传输待核对。终止测试实例后，从同一会话恢复。测试客户端通过实际编辑工具推送 `0f969680`，将标签改为“验收支付客单价”，该提交的父版本为 `e65a9caa`。
- 独立 Git 客户端通过 `fetch`、`show` 与 `ls-remote` 核对了两次编辑的父版本、YAML 内容和起点分支。随后在任务分支创建空提交 `7782fcf2` 模拟其他作者推进。使用旧预期版本调用编辑工具得到 `HEAD_CHANGED` 和该空提交的完整 SHA，`dbt-dev` 仍指向原起点。
- 真实模型第一轮读回能指出标签、分子、分母和 `order_id`，但曾从 SQL 猜错分子的字段映射。补充了在同一提交追查基础指标 YAML 中 `agg`、`expr` 后再解释 SQL 的指引。复测在完整 SHA `7782fcf261d1c1f88fd54e27b0f153f8e978416c` 实际取得了三份原文，独立 Git 核对的分子为 `sum(paid_amount)`，分母为 `sum(paid_order_count)`，订单事实表唯一键为 `order_id`。模型复测回答正确给出了这三项，但正文误引了历史 SHA；实际版本可从各次 `read_file` 回执核对。
- GitLab 和 Gitea 没有提供测试仓库，本次保留为待验。

## 全局约束

- 一个建模会话对应一个任务。用户选择起点分支，服务端固定当时的 SHA，创建 `agent/<会话ID>`。建模读写可在无平台令牌、环境和生效部署时完成。
- 远端支持标准 Git HTTPS 或 SSH。凭据仅由后端持有；仓库取自部署配置，目标引用取自已绑定会话。实例缓存可删除，无共享磁盘和固定实例要求。
- 读固定提交的普通文本；写 `models/` 下普通 `.yml` / `.yaml` 文件；同一次逻辑修改只产生一个提交。保留未改字节、注释和换行。LLM 解释引用时给出文件路径和 SHA。
- 交付点是远端确认保存。真实 dbt 构建、合并、部署和全库结构化资产索引另行立项。原环境问答保留平台取数及资产授权语义。
- 遵循现有 Java 显式类型、字段说明、逻辑块注释、字符串常量和数据库列注释约定。当前工作区直接实施；工具试验的临时 Git 仓库使用操作系统的任务专属临时目录。
- 各任务做红绿测试，交付时按本仓库“一个 plan 一个 commit”合并为一次产品提交。当前索引含已有 AD/MM 变更；提交前逐项核对归属，使用仅含本次改动的暂存内容，保留用户原索引。本文编写不执行实施提交。

## 评审重点

1. 一个实例启动期间，另一个实例仍在生成或推送；浏览器换实例后原登录和会话继续有效（任务 1）。
2. 创建响应丢失后用户重试，起点分支已前进，同名任务分支可能已有无关内容（任务 2）。
3. 分页读取之间分支变化；编辑看似“无需修改”时原依据已过期（任务 3、4）。
4. 两文件修改中包含重复匹配、越界路径、链接、坏 YAML 或中文 CRLF，失败时远端树完整，成功时原文保真（任务 4）。
5. 推送成功但回执未落库，另一实例无缓存且远端又有后续提交；恢复归还原操作的 SHA，终态 Run 不再发起新推送（任务 5）。

## 文件地图与验证约定

为便于定位，下表将 Java 目录记作 **模块/包**。例如 `tool/git/ReadFileTool` 对应 `backend/tool/src/main/java/com/datagent/tool/git/ReadFileTool.java`；其余模块的包名见表。测试遵循对应模块的 `src/test/java/com/datagent/` 目录。

| 任务 | 主要文件与职责 |
| --- | --- |
| 1 多副本运行 | `backend/persistence/src/main/resources/schema-postgresql.sql`、`persistence/{DatabaseStartup,SessionStore,service/PostgresSessionStore,entity/RunEntity,mapper/RunMapper}`；新增 `persistence/RunLeaseService`。`backend/app/pom.xml`、`backend/app/src/main/resources/application.properties`、新增 `app/account/ClusterHttpSessionConfiguration` 负责共享 HTTP 会话；`app/api/RunStreamService` 负责执行期间保活。 |
| 2 会话与分支 | `persistence/{SessionStore,entity/SessionEntity,mapper/SessionMapper,service/PostgresSessionStore}`、同一 schema；`app/api/SessionController`、新增 `app/api/{ModelingBranchesController,ModelingSessionService}`。新增 `tool/git/ModelingGitRepository`；从 `tool/git/GitRepositoryFiles` 复用 Git 进程调用、路径与快照能力。 |
| 3 读取和工具路由 | `tool/git/{GitRepositoryFiles,ListDirectoryTool,ReadFileTool}`、`tool/{AgentTool,ToolRegistry,execution/ToolExecution}`、`backend/agent-runtime/src/main/java/com/datagent/agent/AgentRunner.java`。 |
| 4 构造修改 | 新增 `tool/git/ModelFileEdits`，扩展 `ModelingGitRepository`；`backend/tool/pom.xml` 直接声明工程已使用的 SnakeYAML。 |
| 5 写入与恢复 | 新增 `persistence/{entity/GitEditEntity,mapper/GitEditMapper,service/GitEditStore}`、`tool/git/{EditModelFilesTool,GitEditExecution}`，扩展 schema、`ToolExecution`、`ToolRegistry` 与会话快照。 |
| 6 模型技能 | 新增 `backend/memory/src/main/resources/skills/dbt-modeling/SKILL.md`，调整 `backend/agent-runtime/src/main/resources/prompts/general-system.md` 与 `AgentRunner`。继续通过 `load_skill` 加载。 |
| 7 会话界面与整体验证 | `frontend/src/{chat.tsx,chat-api.ts,environment-picker.tsx}`、新增 `frontend/src/modeling-picker.tsx`；`frontend/test/chat-api.test.mjs`、`README.md`。 |

接口类型约定：`mode` 取 `QA` 或 `MODELING`。既有环境问答沿用 `QA`；旧空环境会话保持只读。`lastConfirmedSha` 初值为起点 SHA。快照增加可空 `modeling.lastEdit:{runId,assistantSeq,callId,state,commitSha?,paths}`，按实际编辑时间返回最近操作，用于跨实例展示原调用的核对结果。

**红绿命令**　在 `data-agent/` 的 PowerShell 中使用以下测试入口。各任务把测试类名代入，先看到该断言失败或新增接口缺失，再实施并用同一命令验证通过。应用集成测试需要 Docker。

```powershell
function Test-AgentPlan([string]$module, [string]$tests) {
    mvn -pl "backend/$module" -am "-Dtest=$tests" '-Dsurefire.failIfNoSpecifiedTests=false' test
    if ($LASTEXITCODE -ne 0) { throw "测试失败 $tests" }
}
```

### 任务 1　验证同一个登录与 Run 可跨副本使用

**接口**　沿用 `SessionStore.beginRun`。集群模式给运行设置实例启动 UUID、数据库时钟的租约截止时间；`RunLeaseService.renew(String runId, UUID owner)` 返回是否仍有执行权，`recoverExpired()` 仅关闭过期运行并按原 runId 释放占用。计划默认值为每 10 秒续租、60 秒到期。单副本沿用既有恢复行为。

- [x] 在 `backend/app/src/test/java/com/datagent/session/ClusterSessionIntegrationTest.java` 用两个应用上下文和一个 PostgreSQL 写用例。`secondReplicaKeepsLiveRun` 断言 B 启动后 A 的活动 runId 不变；`expiredRunReleasesOnlyItsSession` 断言到期后会话可重开，延迟到达的旧写入不能改变新 Run。`loginSurvivesReplicaSwitch` 断言 A 登录后同一 Cookie + CSRF 可在 B 请求，登出后两边都拒绝。
  核心断言：`assertThat(snapshotFromB.activeRunId()).isEqualTo(runOnA);`、`assertThat(statusWithSameCookieOnB).isEqualTo(200);`。
- [x] 运行 `Test-AgentPlan app ClusterSessionIntegrationTest`，记录当前单实例恢复或登录用例的失败。
- [x] 集群部署统一启用 `agent.cluster.enabled=true`。给各副本的 schema 初始化加同一数据库事务级 advisory lock。集群启动及周期清理只调用 `recoverExpired`；独立于模型流和 SSE 续租。到期终结与回收占用在同一事务内，老执行者恢复时在消息追加、回复提交、外部写送出前校验活动运行和租约。已经送出的 Git 写入按任务 5 核对。首次切换到集群模式先排空单实例旧 Run，避免新旧全库恢复逻辑并行。
- [x] 为集群模式复用 PostgreSQL 和 Spring Security，采用 Boot BOM 管理的 `org.springframework.session:spring-session-jdbc`。显式配置集群模式才启用 JDBC 会话，使用对应版本的 PostgreSQL 表定义、既有 Cookie 名及属性、CSRF 和登录轮换行为。共享 HTTP 会话覆盖请求切换；SSE 断连后沿用数据库快照恢复。依赖评估核对 BOM、许可证、运行依赖和兼容性，在 README 标明启用方式。[Spring Session JDBC](https://docs.spring.io/spring-session/reference/configuration/jdbc.html)
- [x] 运行 `Test-AgentPlan app 'ClusterSessionIntegrationTest,SessionStoreIntegrationTest,SessionHttpIntegrationTest'`。集群与原单实例恢复测试同时通过。

### 任务 2　从用户选定的分支创建可重试的建模会话

**接口**　新增 `GET /api/modeling/branches → {branches:string[]}`；扩展 `POST /api/sessions` 支持 `{mode:"MODELING",baseBranch,clientRequestId} → {sessionId}`。原 `{environmentId}` 请求继续可用。快照新增 `mode` 与可空 `modeling:{baseBranch,baseSha,taskBranch,lastConfirmedSha,writeState}`。`ModelingSessionService.create(String agentKey,String baseBranch,UUID clientRequestId)` 返回会话 ID。

- [ ] 新建 `backend/app/src/test/java/com/datagent/api/ModelingSessionIntegrationTest.java`。`retryKeepsOriginalBase` 断言两次响应为同一 ID，远端任务分支等于第一次基线；`independentSessionsHaveSeparateRefs` 断言同起点的两个任务引用不同；`foreignRefIsConflict` 断言不会覆盖冲突分支。补无配置、缺失源分支、重用请求 ID 更换分支、无令牌成功、原未绑定历史会话仍只读的断言。
  核心断言：`assertThat(retry.sessionId()).isEqualTo(first.sessionId());`、`assertThat(remoteTaskHead).isEqualTo(originalBaseSha);`。
- [x] 运行 `Test-AgentPlan app ModelingSessionIntegrationTest` 验红。
- [x] 在 `agent_session` 增加建模绑定列、状态 `CREATING/READY`、按 Agent 和创建键的唯一约束。模式默认环境问答，迁移保留旧空环境行。修改 `agent_guard_session_environment` 插入及不可变检查、`beginRun` 的条件更新和快照映射：合法环境绑定或 READY 建模绑定才能发起 Run。按现有 schema 逐列注释。`GET /api/modeling/branches` 从受信任的 `agent.modeling.git.repository` 获取 Git heads；沿用 OWNER 鉴权，写接口沿用 CSRF。无配置只禁用建模入口。
- [ ] 按请求键先找持久记录，首次才解析并保存起点 SHA；竞争失败方重读胜出的绑定。同键不同意图返回 409。用 `refs/heads/agent/<会话ID>` 和期望引用不存在的原子推送建分支，数据库事务外访问 Git。远端结果未知时保留 CREATING，重试核对同一根提交；READY 重试只返回原 ID。两个临时 bare 远端用真实 Git 测试。
- [x] 运行 `Test-AgentPlan app 'ModelingSessionIntegrationTest,SessionStoreIntegrationTest,SessionHttpIntegrationTest'`；新请求与原会话 HTTP 契约全部通过。

### 任务 3　在建模会话读指定版本，并按模式授权工具

**接口**　建模时 `list_directory(path?,offset?,commitSha?)`、`read_file(path,offset?,commitSha?)` 返回原分页字段及 `commitSha`。省略 SHA 时获取当前任务分支头；续页使用上页 SHA。`ToolRegistry.definitions(mode)` 与实际执行分派共用模式规则。使用任务 2 的会话绑定。

- [ ] 扩展 `backend/tool/src/test/java/com/datagent/tool/git/RepositoryFileToolsTest.java` 和 `backend/tool/src/test/java/com/datagent/tool/ToolRegistryTest.java`。`secondPageStaysAtFirstCommit` 断言两页的 SHA 相同且拼出旧原文，下一次无 SHA 读取为新版本；`cannotReadUnrelatedCommit` 拒绝其他分支独有 SHA；`qaStillChecksDeployment` 验证原只读行为。
  核心断言：`assertThat(page2.commitSha()).isEqualTo(page1.commitSha());`、`assertThat(modelingToolNames).doesNotContain("search_assets");`。
- [ ] 运行 `Test-AgentPlan tool 'RepositoryFileToolsTest,ToolRegistryTest'` 验红。
- [x] 将现有部署来源解析与 `Snapshot` 的 `ls-tree/cat-file` 读取分开。建模的仓库及 ref 取自会话；显式 SHA 须属于绑定任务分支历史。加深浅拉取以验证祖先，缓存缺失时从远端恢复。隔离并发 fetch 的工作引用，复用原路径、普通文件、UTF-8 和分页规则。平台问答的参数、版本核对和回执保持兼容。
- [x] 在 `ToolExecution` 锁定运行时取得会话模式，对未授权工具名在执行前拒绝；在 `AgentRunner` 用同一模式发布工具定义。建模时提供公共工具和 Git 读工具，屏蔽平台资产工具及其历史版本复核。问答会话继续发布原工具。任务 5 只向建模模式添加编辑。旧 Git/平台问答摘要中的 buildId 逻辑继续走原路径。
- [x] 运行上面的 tool 测试及 `Test-AgentPlan app 'AgentRunnerTest,AssetConversationIntegrationTest'`；分页、模式拒绝和已有部署问答均通过。

### 任务 4　从整批 YAML 编辑生成可重建的候选提交

**接口**　`ModelingGitRepository.prepare(String parentSha,List<ModelFileEdits.Change> changes,CommitStamp stamp) → Candidate`。`CommitStamp` 固定作者、提交者、时间、时区与消息。`Candidate` 含父 SHA、候选 SHA 和实际变更路径；无变化时两个 SHA 相等。输入操作为 `create(path,content)` 或 `replace(path,oldText,newText)`；同一文件多个替换按输入顺序执行。

- [x] 新建 `backend/tool/src/test/java/com/datagent/tool/git/ModelFileEditsTest.java`。`twoFilesOneCommit` 断言候选唯一父提交及两份 blob；`replacementPreservesChineseCommentsAndCrlf` 用字节比较；`rejectsInvalidBatch` 覆盖父路径链接、子模块、目录穿越、空或多处匹配、已存在的创建目标、坏 YAML、SQL 写入，断言整批失败且远端头不变。`sameStampRebuildsSameSha` 在空缓存重建比较 SHA。
  核心断言：`assertThat(remoteHeadAfterFailure).isEqualTo(parentSha);`、`assertThat(candidateFromFreshCache.sha()).isEqualTo(firstCandidate.sha());`。
- [x] 运行 `Test-AgentPlan tool ModelFileEditsTest` 验红。
- [x] 直接在原文上做精确替换，按 `models/` 路径组件和普通文件模式检查新旧目标，保留原文件模式。用项目同版 SnakeYAML 安全解析修改后的完整文档，解析只作基础语法校验。每次候选使用独立临时索引，基于父 tree 生成变更后的 tree、blob 和单父 commit。候选构建阶段不更新远端引用。按仓库对象格式工作，测试用实例临时目录独立清理。
- [x] 运行 `Test-AgentPlan tool 'ModelFileEditsTest,GitRepositoryFilesTest'`，并核对失败批次未改动远端。无变化的版本复核在任务 5 验证。

### 任务 5　将编辑注册为工具，推送后可幂等恢复

**接口**　新增 `edit_model_files({expectedSha,changes:[{op,path,content?|oldText?,newText?}]})`。成功返回 `{state:"PUSHED"|"UNCHANGED",commitSha,paths}`；冲突返回 `{code:"HEAD_CHANGED",currentSha}`，结果待核对返回 `{code:"PUSH_UNCONFIRMED",lastConfirmedSha}`。`GitEditExecution` 接收可信运行身份、任务 2 的绑定和任务 4 的候选，写入效果与面向模型的最终回执一一对应。

- [ ] 新建 `backend/app/src/test/java/com/datagent/session/GitEditRecoveryIntegrationTest.java`，通过真实 bare 远端、PostgreSQL、两个独立缓存，在“服务端已更新引用，客户端未收到成功”和“已推送、回执未持久化”两处注入故障。`recoverAfterAnotherCommit` 断言新副本识别候选为当前头祖先并返回原 SHA；`terminalRunNeverRepushes`、`staleNoopReturnsConflict`、`concurrentEditAdmitsOnePush` 各验证对应结果。补断言本次操作身份在两个 Run 使用相同 callId 时仍能区分。
  核心断言：`assertThat(recovered.commitSha()).isEqualTo(originalCandidateSha);`、`assertThat(additionalCommitsAfterRecovery).isZero();`。
- [x] 运行 `Test-AgentPlan app GitEditRecoveryIntegrationTest` 验红。
- [x] 新增 `agent_git_edit` 纳入既有审计列与触发器。唯一操作键为 `(run_id,assistant_seq,call_id)`，每个会话最多一条待核对写入。短事务锁会话及 Run，持久化父 SHA、候选 SHA、确定性提交元数据、状态及路径；从已持久助手消息按操作键取回完整参数。通过唯一键复用同一操作。确保缓存清空后仍能重建。
- [x] 注册 `EditModelFilesTool`；扩展 `AgentTool` 和 `ToolRegistry` 的数组元素校验，仅为新工具接受对象数组；既有字符串数组契约继续校验。拒绝缺失、混用、额外字段；用结构化 `Message.result` 返回路径数组。由 `ToolExecution` 进入专用远程写入分派，Git I/O 位于事务外。
- [x] 推送前检查运行可写及候选的唯一父提交，以目标完整 ref 和明确的预期父 SHA 执行 Git lease 比较更新，禁止覆盖其他历史或重建已删除的引用。无变化也要查远端头。将最终状态、lastConfirmedSha 和原调用回执原子提交。超时保留待核对状态；待核对提示通过独立操作状态展示，不能作为已完成的工具回执拦截恢复。
- [x] 新写入及原调用重试均先恢复待核对项。远端包含候选则补记成功，原父仍是分支头且原运行活跃时才可重推同一候选；已终结的 Run 只核对、标记未送达或冲突。原 Run 已失败时把最终结果关联到原操作，在快照中呈现，避免向封存消息序列插入伪造的成功对话。分支缺失、历史改写及暂时不可达分别回报；待核对期间保留上次确认 SHA。
- [x] 运行 `Test-AgentPlan app 'GitEditRecoveryIntegrationTest,SessionStoreIntegrationTest'` 和 `Test-AgentPlan tool ToolRegistryTest`。检查 git log、操作记录和原调用的最终回执，确认一次逻辑编辑只出现一次。

### 任务 6　让模型仅靠 Git 读懂刚推送的资产

**接口**　复用 `load_skill`，新增 `dbt-modeling`。面向用户的证据包括任务分支 SHA、仓库相对路径、定义中的真实字段或表达式；关联定义跨文件时继续读同一版本。

- [x] 新建 `backend/app/src/test/java/com/datagent/assets/ModelingConversationIntegrationTest.java`。用小型合成 dbt 工程，固定工具调用序列：第 1 轮从两个基础指标创建比率并推送；第 2 轮新实例无缓存，读取已推送 YAML，说明分子、分母、所属或引用的模型以及维度。断言第二轮模型输入含真实回执、文件路径、表达式和提交 SHA，平台客户端零交互。再人工修改分母，下一轮断言取新版本。
  核心断言：`assertThat(secondTurnToolPayloads).contains(metricExpression, yamlPath, pushedSha);`、`verifyNoInteractions(platform);`。断言材料来自工具回执，实际模型的中文回答由任务 7 独立核对。
- [x] 运行 `Test-AgentPlan app ModelingConversationIntegrationTest` 验红。
- [x] 调整 `general-system.md` 中无条件“查资产先加载 asset-discovery”的规则，按服务端会话模式引导到对应技能。`dbt-modeling` 用仓库实际 `models/columns/metrics`、顶层派生指标、跨文件引用和 SQL 字段举例，要求重新核实现时口径，明确数据库表、dbt 模型、语义维度和平台授权的区别。顶层派生指标报告引用的模型，避免杜撰单一归属。 对指代“刚才那个指标”的追问保留用户意图，要求用当前任务头重读相应文件；历史回答、摘要、旧 SHA 只提供线索。
- [x] 运行 `Test-AgentPlan app 'ModelingConversationIntegrationTest,AssetConversationIntegrationTest,PlatformAssetConversationTest'`。脚本化模型验证工具和上下文。另在任务 7 使用实际模型进行自然语言提问，单独记录识别正确性。

### 任务 7　接入建模会话界面，验证发布候选版本

**接口**　`listModelingBranches(signal?) → Promise<string[]>`、`createModelingSession(baseBranch,clientRequestId,signal?) → Promise<string>`。原 `createSession(environmentId,signal?)` 保留。快照 `modeling.writeState` 展示 `IDLE/PENDING`，最近写入的最终回执关联原调用。

- [ ] 扩展 `frontend/test/chat-api.test.mjs`。`createModelingSessionReusesRequestId` 用捕获请求断言重试携带同一键，选择新意图时换键；`modelingWithoutEnvironment` 断言建模模式走分支端点，环境问答仍走原端点。用 `node --test frontend/test/chat-api.test.mjs` 验红。
  核心断言：`assert.equal(requests[0].body.clientRequestId, requests[1].body.clientRequestId)`、`assert.equal(requests.some(r => r.url === '/api/environments'), false)`。
- [x] 在新会话页提供“指标问答 / 模型编辑”入口，按选择挂载对应 picker。建模创建请求 ID 在网络重试及页面刷新时复用（保存未完成意图到浏览器会话存储）；变更所选分支后创建新意图。渲染起点、任务分支、最近确认的 SHA 和待核对状态。将聊天发送、输入框、补充和回执刷新中的 `environmentId` 门槛统一改为“环境已绑定或建模会话 READY”；历史未绑定会话仍可查看。工具完成及 SSE 断流后从会话快照恢复状态。
- [x] 运行 `node --test frontend/test/account-api.test.mjs frontend/test/chat-api.test.mjs frontend/test/steer-state.test.mjs`、`npm --prefix frontend run build` 和 `mvn clean verify`。前端测试及构建成功，Maven 显示 BUILD SUCCESS。按产品 README 准备依赖，保留现有回归测试。更新 README 的模式、配置、集群启动和验收说明。
- [ ] **真实资产识别。** 使用未绑定指标平台令牌的账号和授权测试仓库，从 UI 创建任务、连续两轮调整同一个比率；用独立 Git 客户端检查两次提交和原起点。换副本，提问“它的分子、分母是什么，按什么粒度，哪个文件定义？”，以真实远端 YAML、SQL 和 SHA 核对回答。另测旧环境问答。记录使用的模型和实测结果，不把脚本化回复计为真实模型验收。
- [ ] **真实托管互通。** 在获授权的 GitHub、GitLab、Gitea 测试仓库逐一列分支、建任务、读原文、提交两个文件、模拟另一作者先推进、换空缓存重读。各记录服务类型/版本、传输、父与子 SHA、冲突结果。无远端或凭据的项目标记待验，不将本地 bare 测试充当远端实测。
- [x] **提交。** 在根仓库及 data-agent 检查 `git status --ignore-submodules=none` 和暂存差异；只提交本计划实施产生的代码、测试和对应文档，建议消息 `feat: 支持通过远程 Git 建模会话编辑 dbt 模型`。实施前已有的暂存和未暂存文件应分别核对；涉及同一文件时按变更块选择。
