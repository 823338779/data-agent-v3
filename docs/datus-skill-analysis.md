# 从 Datus 到当前 Agent 的 Skill 建议

调研基线为本机 Datus `f0eb08152`、Agent `a20e093` 和 `metrics_store` 检出 `8d13ee7`。本轮选择完善 [dbt 模型开发](../skills/dbt-model-development/SKILL.md)，并新增 [MetricFlow 指标开发](../skills/metricflow-metric-development/SKILL.md)。下表中的模型审查和口径查询保留为后续候选。

**落地验证。** 使用项目配置的模型对两类开发请求各运行五次基线对照与五次最终版本复测。模型改名用例的最终五次回答都先用 `dbt ls` 核对下游范围；指标用例的最终五次回答均在表达式中显式处理零分母。真实聊天分别验证了字段改名影响分析、指标开发及口径查询的路由。指标开发首次会把缺失退款擅自补零；修订后，同一问题的真实会话保留了输入缺失的 NULL 语义。将其生成的 YAML 放入目标仓库基线 `d6fca988` 的临时检出，实际运行 `dbt parse`，并在两份 manifest 中核对了派生类型、输入指标和表达式。本次验证到语义产物解析，未执行该示例指标的数值查询，也未改动绑定仓库。

优先新增 **MetricFlow 指标开发**，让“新增一个可按维度查询的指标”有自己的入口。现有 **dbt 模型开发**继续交付有固定行粒度的 SQL 模型、YAML 和数据测试。其次可增加只读的模型变更审查，让用户检查人工改动或已有草稿。三者都可以使用当前 Git 工具。[现有 Skill](../skills/dbt-model-development/SKILL.md) · [首版设计与验收案例](superpowers/specs/2026-12-06-dbt-model-development-design.md) · [Git 工具实现](../backend/app/src/main/java/com/metricplatform/runtimeimpl/tool/git/)

## Datus 哪些做法适合迁移

Datus 默认扫描项目、用户和随包 Skill 目录。本地版本的 `datus/resources/skills/` 有 20 个生产随包 Skill。`sql-analysis`、`sql-optimization`、`data-profiler` 等位于 `tests/data/skills/`，是测试夹具。普通 Skill 由 `load_skill` 加载；表校验等 validator 另有执行入口。交付节点的 `ValidationHook` 从工具结果收集实际交付对象，结束时先运行内置检查，再在启用时对匹配目标执行 validator。对表而言，`table-validation` 只检查有依据的列、类型和可空性，业务金额与键集合另行对账。[目录配置](../../Datus-agent/datus/tools/skill_tools/skill_config.py) · [随包技能](../../Datus-agent/datus/resources/skills/) · [测试夹具](../../Datus-agent/tests/data/skills/) · [加载工具](../../Datus-agent/datus/tools/skill_tools/skill_func_tool.py) · [校验入口](../../Datus-agent/datus/validation/hook.py) · [表校验正文](../../Datus-agent/datus/resources/skills/table-validation/SKILL.md)

当前 Agent 默认从 `./skills` 注册，模型按名称调用 `read_skill` 取正文。Git 工具可以列目录、逐字搜索、分段读取、编辑和检查差异；同仓同分支的读取能看到会话草稿。新增 Skill 可直接写成单个 `SKILL.md` 并重启加载。附属参考文件、脚本、`kind: validator`、`allowed_agents` 都不会因写进 Skill 而获得相应的执行能力。运行时举例应让 Agent 到绑定仓库读实际文件，本文的相邻检出仅用于调研。[运行时说明](skills.md) · [默认配置](../backend/app/src/main/resources/application.properties) · [草稿读取实现](../backend/app/src/main/java/com/metricplatform/runtimeimpl/tool/git/GitRepository.java)

## 可以新增的 Skill

| 优先级与建议名称 | 触发与可交付结果 | 借鉴与依据 |
| --- | --- | --- |
| 先做 `metricflow-metric-development` | 用户要求定义或修改可复用指标。先查名称及同义口径、基础指标、时间轴、实体和可达维度。复用能满足需求的定义，确有缺口时按目标仓库格式编辑 YAML 并给出验证用例。例如定义发生期退款成交金额比，分别按退款发生日和下单日聚合已有指标，再按共同期间相除。 | Datus 的 `dosi-semantic-authoring` 将语义建模独立出来，建模规则服从活动引擎；此处应沿用 MetricFlow 项目已有的 simple、ratio 或 derived 写法。[Datus 语义编写](../../Datus-agent/datus/resources/skills/dosi-semantic-authoring/SKILL.md) · [基础退款指标](../../metrics_store/models/ecommerce/refunds.yml) · [经营指标示例](../../metrics_store/models/ecommerce/operating_metrics.yml) |
| 次做 `dbt-model-review` | 用户要求审查指定模型或会话草稿。读取 diff、上游、相关 YAML 和测试；按“文件行号、会产生哪种错误、哪个用例能检出”交付问题。例：库存快照的唯一键应覆盖店铺、商品和日期。单纯完成开发后的自查仍留在现有 Skill。 | 借用 Datus 区分列契约与数据内容的做法；本项目可从声明和 SQL 静态判断，实际数据质量需运行测试。[Datus 表校验](../../Datus-agent/datus/resources/skills/table-validation/SKILL.md) · [快照粒度测试](../../metrics_store/tests/ecommerce_stock_snapshot_grain.sql) · [现有只读审查样例](../examples/skills/source-review/SKILL.md) |
| 有口径咨询需求时再做 `metric-definition-lookup` | 用户问“退款金额算在哪天”“上周环比如何处理前周为零”。沿 YAML 引用回到基础指标及 SQL，返回口径、单位、业务日期、空值规则与文件行号；用户要实际数值时须有对应查询结果。 | 借用 `init` 从项目材料提取已确认事实的做法。对于查询已有定义，Git 读取已经足够。[Datus 项目初始化](../../Datus-agent/datus/resources/skills/init/SKILL.md) · [环比与退款口径](../../metrics_store/models/ecommerce/operating_metrics.yml) · [带行号读取](../backend/app/src/main/java/com/metricplatform/runtimeimpl/tool/git/GitReadTool.java) |

## 现有 dbt Skill 应补哪些指令

现有正文已经覆盖 SQL 与自然语言两类输入、粒度、关联扇出、零和 NULL、分组对账、续改、草稿与提交。建议补下面四条判断，并沿用项目已有验收案例。[现有正文](../skills/dbt-model-development/SKILL.md) · [Datus 的输入分流与续改](../../Datus-agent/datus/resources/skills/gen-table/SKILL.md)

1. **用交付物区分物理模型与指标。** “给我可按店铺查询的成功退款金额”先查已有指标 `successful_refund_amount`。“给我一张每店每日一行、仅在有成功退款时出行的表”则需要先筛 `SUCCESS` 再分组。已有指标的 `CASE ... ELSE 0` 允许只有失败流水的组贡献零；已有 `daily_refund_reporting` 又在汇总后丢失了店铺键。验收要同时覆盖“只有失败流水不出行”和“成功金额恰为零仍出行”。[退款指标](../../metrics_store/models/ecommerce/refunds.yml) · [现有按日模型](../../metrics_store/models/ecommerce/daily_refund_reporting.sql) · [案例预期](superpowers/specs/2026-12-06-dbt-model-development-design.md)
2. **改已有模型时先查下游。** 发现改名、删列、换粒度或变更业务日期时，用 `git_search` 查模型名、旧列名和旧指标名，再读直接引用它们的 SQL、YAML 与测试。列出受影响的消费者，以及需要随本次调整的引用。逐字搜索只能定位文本命中，宏生成的引用仍需单独核对。[Git 搜索实现](../backend/app/src/main/java/com/metricplatform/runtimeimpl/tool/git/GitSearchTool.java) · [通过名称引用基础指标的实例](../../metrics_store/models/ecommerce/operating_metrics.yml)
3. **把输出列写成可检查的约定。** 有明确要求时，核对列名、单位、类型和可空性；缺少线上 schema 证据时注明依据来自源定义、表达式还是模型 YAML。按变更选最小测试，例如用组合唯一性捕获重复快照，用逐单对账捕获订单头金额被复制到每条明细。报告哪一类错误会留下哪一个失败键。[Datus 列契约](../../Datus-agent/datus/resources/skills/table-validation/SKILL.md) · [逐单对账](../../metrics_store/tests/ecommerce_order_reconciliation.sql) · [组合唯一性](../../metrics_store/tests/ecommerce_stock_snapshot_grain.sql)
4. **交付与草稿对应的验证步骤。** 写出实际模型和此次新增测试名，检查选择范围能覆盖该测试。对 `metrics_store` 的语义变更还应查看 `scripts/verify_ecommerce.py`：它精确比对语义模型和指标全集，新增公开指标时需同步预期集合并选代表性分组写查询验收。单给 manifest 只验契约；提供 profile 后才会执行 MetricFlow 查询并与独立源 SQL 对账。将“已核对差异”“已写测试”“实际运行结果”分别报告。[验收脚本](../../metrics_store/scripts/verify_ecommerce.py) · [目标环境与运行方式](../../metrics_store/README.md)

## 哪些建议需要运行时支持

若要在对话中保证“这份草稿通过构建”，首先需要能取得该版本草稿、在隔离目标 schema 运行 dbt、返回执行结果的工具。现有指标服务从远端指定提交构建，不能据此推断未提交的会话草稿已经通过。若希望像 Datus 一样自动阻断或重试，还需将检查结果和交付对象接入 Agent 生命周期。Superset、Grafana、Airflow、跨库迁移及知识库构建也各自依赖其连接器、调度或存储接口，当前优先级低于基于 Git 的建模、审查和口径解释。[当前 Skill 能力](skills.md) · [构建发布边界](../../metrics_store/README.md) · [Datus 交付节点](../../Datus-agent/datus/agent/node/deliverable_node.py) · [Datus 随包技能](../../Datus-agent/datus/resources/skills/)
