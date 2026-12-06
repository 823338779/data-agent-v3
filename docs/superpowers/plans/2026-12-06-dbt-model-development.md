# dbt 模型开发 Skill 实施计划

> **实施方式**　确认执行方式后，使用 `superpowers:executing-plans` 在当前会话逐项执行，或使用 `superpowers:subagent-driven-development` 分任务实施与审阅。用下方复选框记录进度。

**目标**　交付一个运行时 Skill，让 Agent 按业务需求或用户提供的 SQL，在绑定的 dbt 仓库中开发模型，并交付可审阅的草稿。

**架构**　沿用现有注册表发现 Skill，由 `read_skill` 读取正文；已有 Git 工具负责读取模型、编辑和展示草稿。独立的 dbt 环境负责执行草稿验证。

**技术栈**　UTF-8 Markdown、YAML front matter、现有 Spring Agent 运行时、Gitea 和目标工程已使用的 dbt 适配器。

**设计依据**　[已确认的设计与验收样例](../specs/2026-12-06-dbt-model-development-design.md)

## 全局约束

- Agent 仓库只需新增 `skills/dbt-model-development/SKILL.md`。模型 SQL、YAML、数据测试属于用户绑定仓库的会话草稿。
- 使用用户指定的已有分支、仓库现有依赖和命名习惯。经用户明确要求才提交模型草稿。
- 退款字段、状态和样例数值只用于验收。第一版不扩展 Java 运行时、语义层、DDL 或 dbt 执行工具。

## 审阅重点

| 情况 | 预期行为 | 核验位置 |
| --- | --- | --- |
| 只有指标查询，或建模请求缺少分支 | 查询保持只读；建模请求先确认目标分支 | 任务一 |
| 用户提供完整 SQL，或仓库已有同口径模型 | 核对来源和粒度，避免重复追问或重复建模 | 任务一 |
| 在同一会话续改模型 | 先查看已有差异，保留之前的修改 | 任务二 |
| 只有失败退款、没有流水、成功金额为零 | 前两种不出行，第三种保留零金额行 | 任务三 |
| 退款跨订单日期，或同日金额分错门店 | 按退款日归属，逐店逐日比对并独立核对每日合计 | 任务三 |

## 任务一　交付可加载的通用建模 Skill

**文件与入口**　创建 `skills/dbt-model-development/SKILL.md`。参考 `examples/skills/source-review/SKILL.md` 的元数据格式。输入是自然语言需求或已有 SQL，输出是指导现有工具完成建模的中文正文。

- [x] 从 Agent 仓库根目录运行 `Test-Path -LiteralPath skills/dbt-model-development/SKILL.md`，记录新增前基线（预期为 `False`）。
- [x] 写入 `name: dbt-model-development`，中文描述列明“在 dbt 仓库新增或修改模型、把已有查询落成模型”。正文给出四个动作：查项目及上下游依据，确定粒度和业务口径，编辑 SQL/YAML/测试草稿，核对差异并说明验证状态。规定复用现有模型和实际的 `ref`、`source` 依赖，只有影响结果且无法从仓库确定的歧义才追问。
- [x] 运行现有回归测试：`.\mvnw.cmd -pl backend/app -am test '-Dtest=FileSystemSkillRegistryTest,SkillsInterceptorTest,ChatSkillsIntegrationTest' '-Dsurefire.failIfNoSpecifiedTests=false'`。预期 Maven 输出 `BUILD SUCCESS`。这些测试覆盖加载机制，实际新文件的发现由下一步验证。
- [x] 从项目根目录启动或重启验收用 Agent。默认扫描 `./skills`；若验收服务设置了 `AGENT_SKILLS_DIRECTORY`，将此 Skill 放到该根目录的直接子目录。在新会话明确点名 Skill，确认工具记录出现成功的 `read_skill({"skill_name":"dbt-model-development"})`。
- [x] 用独立会话检查三类输入：普通指标查询不触发模型编辑；未给分支的开发请求先询问分支；给出分支及仓库中某个模型的完整 SQL，请求实现同样的模型时，应能指出已存在的文件和依据。对自然语言口径有实质歧义的请求，检查它先查现有定义，再只追问尚未确定的业务决定。
- [x] 核对本地实现差异仅含该 Skill，提交该文件，建议提交说明为 `feat: 添加 dbt 模型开发 Skill`。

## 任务二　从聊天入口验收真实草稿

**输入与产物**　使用已配置有效 Gitea 凭据的验收账号，其绑定仓库和指定的已有分支应含 `models/ecommerce/refunds.sql`、`refunds.yml`。产物为同一会话内的模型 SQL、模型 YAML 和数据测试草稿。下列名称随仓库惯例确定，运行命令使用草稿中的实际模型名。

- [x] 在新会话发出验收请求，将分支替换为实际分支：“在分支〈已有分支〉开发 dbt 模型，按门店统计每日退款金额。按退款发生日，只计成功退款；没有成功退款不出行，有成功退款即使合计为零也出行。请给我草稿。”
- [x] 核对工具记录：读取 Skill 后，Agent 通过 `git_list`、`git_search`、`git_read` 定位项目结构和相关定义，实际查看了退款 SQL、YAML 及相关测试；用 `git_begin_edit` 绑定分支，`git_edit` 写入草稿，最后用 `git_diff` 核对。记录分支、`baseCommitSha` 和变更路径供任务三使用。
- [x] 阅读差异。SQL 应从 `ref('refunds')` 先筛选 `refund_status = 'SUCCESS'`，按 `store_id, refund_date` 汇总 `refund_amount`。YAML 写清一行的含义、业务日期、金额单位和出行条件。数据测试须检出重复键、缺失或多余的门店日期组合，以及每日金额差异。
- [x] 在原会话仅要求补充金额列说明。确认 Agent 先查 `git_diff`，保留前一轮的模型和测试。确认最终状态为 `DRAFT`，反馈含实际路径、口径、测试覆盖和对应的 dbt 命令，明确测试尚未运行；两轮均未调用 `git_commit`。

## 任务三　对同一份草稿执行 dbt 验证

**输入与产物**　使用任务二的基线 SHA、完整草稿和目标仓库 README 中的适配器、profile、测试 schema 配置。产物为实际 dbt 构建结果及与设计样例逐行比对的结果。

- [x] 在临时检出中定位到 `baseCommitSha`，按草稿文件清单应用改动。逐文件对照 `git_diff`；若差异被截断，用 `git_read` 的 `nextLine` 续读完整草稿。确认 SQL、YAML、测试内容与会话一致。
- [x] 在与源 schema 分离的验收 schema 中准备好上游 `refunds`，以实际模型名执行 `dbt build --select <模型名>`。检查输出中包含模型和草稿中的每项数据测试；如测试未被选中，按节点名显式运行。记录目标、节点、通过和失败数量。缺少 profile、适配器或源表权限时标记“dbt 执行待验证”，保留任务二已取得的结果。
- [x] 在隔离的测试数据环境中，用设计表的输入验证同一模型 SQL：让 A 的次日退款对应前一日订单，包含 B 的失败退款、C 的成功零金额和 D 的无流水情形。按门店及日期比较完整结果，预期恰为 `(A,12-01,14)`、`(C,12-01,0)`、`(A,12-02,3)`、`(B,12-02,7)`。两个日期的金额合计分别为 14、10。使用临时测试数据，保留原始业务表。
- [x] 汇总实际工具记录、差异清单、dbt 执行结果和样例结果。发现偏差时，回到任务一修正通用指令，并重新生成草稿验收。整个验收过程无需推送模型草稿。

## 执行记录

- Skill 实现在本地分支 `codex/dbt-model-development`，提交 `a20e093`。后端 135 项测试全部通过。
- 通过真实聊天接口核对按需加载、查询只读、缺分支、复用已有 SQL 和口径澄清。最终验收会话为 `dbt-skill-check-20261206-draft-v2`，绑定 `agent-admin/metrics` 的 `main`，基线 `d6fca988`。续改只更新金额列的 YAML 说明，5 个文件均保留在草稿中。
- 将该会话的最终草稿还原到相同基线，分别在 StarRocks 真实数据与隔离样例环境执行 `dbt build --select daily_store_refunds`。每次均通过 1 个模型和 7 项测试。样例逐行匹配设计；另行注入重复键、缺失零金额组、多余失败组、同日错分门店与一分钱差额，测试均检出。
