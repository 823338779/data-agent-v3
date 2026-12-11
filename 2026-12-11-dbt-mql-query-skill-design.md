# `dbt-mql-query` Skill 与 `references/` 按需加载设计

## 1. 意图与背景

当前工程的指标查询基于绑定 Git 仓库中的 dbt 语义模型资产，底层通过 `query_metrics`（JSON 参数协议，下文统称 **MQL / `metric_query_language`**）与 `query_sql`（只读 StarRocks SQL）两个工具执行。

现有的 `skills/dbt-metric-query/SKILL.md` 存在三个明显局限：
1. **默认意图全部来自用户直给**：文档以“用户的意思 → 如何填写”的对照表组织，没有明确表达当 LLM 在自主进行数据分析（如归因拆解、多期对比、异常验证）时，如何基于 dbt 已有资产**自主识别所需资产并生成结构化查询意图**。
2. **认知主干与细节规范混杂**：资产发现、MetricFlow 维度路径推导、参数协议规则、示例、数据集 SQL 兜底全部堆在一个文件中，后续持续扩充 MQL 表达与分析模式会导致单文件臃肿、稀释主干指令。
3. **运行时不支持读取 Skill 附属参考文档**：`FileSystemSkillRegistry` 与 `ReadSkillTool` 目前只能按 `skill_name` 读取 `SKILL.md` 正文，模型没有本地文件读取工具，因此无法按需加载 `references/` 文档。

本次设计的目标是在不改变 `query_metrics` / `query_sql` 后端协议的前提下，将现有查询 Skill 升级为 `dbt-mql-query`，采用**精炼主干 `SKILL.md` + `references/` 按需参考文档**的结构，并补齐后端按需读取 Skill 参考文档的基础能力。

---

## 2. 目标、非目标与反目标

### 目标（Goals）
- 清晰表达并规范一条通用的四段式 MQL 查询工作流：
  1. **分析 dbt 已有模型定义**（读仓库语义模型、指标、实体与时间维度）
  2. **筛选当前问题所需的资产**（明确需要哪些指标、维度、时间窗和基数约束）
  3. **明确或生成查询意图**（同时覆盖“用户直给查询需求”和“LLM 自主分析生成验证意图”）
  4. **组装合法的 MQL（`query_metrics`）参数并核对回执**
- 将原 `skills/dbt-metric-query` 改名为 `skills/dbt-mql-query`，并将详细推导规则、协议规范、场景示例和 SQL 兜底拆分到 `skills/dbt-mql-query/references/`。
- 扩展 `FileSystemSkillRegistry` 与 `ReadSkillTool`，支持模型通过 `read_skill` 按需读取已注册 Skill 目录下 `references/` 中的参考文档。
- 同步更新工程内其他 Skill 对旧名称 `dbt-metric-query` 的引用。

### 非目标（Non-Goals）
- **不新增或修改 MQL 底层查询协议**：继续使用现有 `query_metrics` 的 JSON Schema（`backend/tool/src/main/resources/metric-platform/query-metrics.schema.json`）与 `QueryMetricsTool`。
- **不改变 Git 工具或账号仓库隔离模型**：继续通过现有 `git_*` 工具从当前账号绑定的单一 Gitea 仓库读取 dbt 定义。
- **不引入通用本地文件读取工具**：只开放已注册 Skill 目录下的 `references/` 只读访问，不开放任意路径读取。

### 反目标（Anti-Goals）
- **不要让模型在未核实 dbt 资产或权限被拒（403）时绕过 MQL 去写 `query_sql`**：`query_sql` 仍严格作为“MQL 协议无法表达”时的受控兜底。
- **不要把参考文档注册成平级顶级 Skill**：避免污染系统提示词中的 Skill 目录列表，增加模型误选成本。
- **不要在 `SKILL.md` 中重复堆砌参考文档全文**：主干只保留流程、硬性边界和参考文档索引。

---

## 3. 约束条件

- **编码规范**（`AGENTS.md`）：
  - 禁止防御性编程；
  - 直白清楚地表达业务目的和逻辑；
  - Java 代码禁止使用 `var` 声明变量。
- **安全边界**：`FileSystemSkillRegistry` 在启动时扫描并登记每个 Skill 目录 `references/` 下的合法参考文件（映射表白名单），调用时只按已登记的名称查找读取，**绝不用模型输入直接拼接文件系统路径**。
- **兼容性**：`read_skill` 新增的 `reference` 参数必须为可选参数；不传 `reference` 时与原行为完全一致（返回 `SKILL.md` 正文）。

---

## 4. 方案对比与选型

| 方案 | 做法 | 优点 | 缺点 / 权衡 |
| --- | --- | --- | --- |
| **方案 A（已选）** | 改名为 `dbt-mql-query`，主干 `SKILL.md` + 4 份 `references/` 文档（保留 SQL 兜底参考）；扩展 `read_skill` 支持按需读取 `references/` | 主干精炼、上下文开销低；通用 `references/` 机制可供所有 Skill 复用；保住“优先 MQL、受控兜底 SQL”的边界 | 需少量后端改动（`FileSystemSkillRegistry`、`ReadSkillTool`、`SkillCatalogInterceptor` 及测试） |
| 方案 B | 拆成 `dbt-mql-query` 与 `dbt-dataset-sql-query` 两个独立 Skill + `references/` | MQL Skill 边界最纯粹，不含任何物理 SQL 概念 | 增加顶级 Skill 数量与路由决策成本，且跨 Skill 约束 403 不切 SQL 更脆弱 |
| 方案 C | 不改后端，全部内容内联到单个 `SKILL.md` | 零 Java 改动，上线最快 | 单文件膨胀至 250+ 行，每次调用全量注入上下文，难以持续维护与扩展 |

---

## 5. 详细设计

### 5.1 后端：`read_skill` 支持读取 Skill 的 `references/`

1. **`SkillMetadata`（`backend/tool/src/main/java/com/dataagent/tool/skills/SkillMetadata.java`）**
   - 保持对外部目录暴露的精简信息，或在注册表内部单独维护 `Map<String, Map<String, Path>> referencesBySkill`（推荐后者，不把参考文件路径塞进每轮的 Skill Catalog 系统提示词，保持 Catalog 轻量）。
2. **`FileSystemSkillRegistry`（`backend/tool/src/main/java/com/dataagent/tool/skills/FileSystemSkillRegistry.java`）**
   - 启动扫描每个 Skill 目录时，如果存在 `references/` 子目录，扫描其中的普通 UTF-8 文件（支持单层文件名如 `intent-to-mql.md`），按排序后的文件名登记到该 Skill 的参考文档白名单中。
   - 新增重载方法 `readSkill(String name, String reference)`：
     - `reference` 为 `null` 或空字符串时，沿用现有逻辑返回 `SKILL.md` 去除 front matter 后的正文。
     - `reference` 非空时，在已登记的白名单中查找对应文件并返回全文；未找到时抛出明确的 `IllegalArgumentException`，列出该 Skill 可用的参考文档名称，便于模型纠错。
   - 保持原有安全原则：模型输入仅作为 Map 的查找键，不参与路径拼接。
3. **`ReadSkillTool`（`backend/tool/src/main/java/com/dataagent/tool/skills/ReadSkillTool.java`）**
   - `ReadSkillArguments` 增加可选字段：
     - `@JsonProperty("reference") @ToolParam(required = false, description = "可选，按技能正文指引读取该技能 references 目录下的参考文档名，例如 intent-to-mql.md")` `String reference`
   - 更新工具描述：说明不传 `reference` 读 `SKILL.md` 正文，传 `reference` 读该技能指定的参考文档。
4. **`SkillCatalogInterceptor`（`backend/runtime/src/main/java/com/dataagent/runtime/interceptor/SkillCatalogInterceptor.java`）**
   - 将原提示词中的“不能访问的附属文件或不能执行的脚本应说明限制”调整为：
     - 明确说明若技能正文指引了 `references/` 参考文档，可再次调用 `read_skill(skill_name, reference)` 按需读取；未提供的附属文件或不能执行的脚本仍应说明限制。
5. **契约测试与单元测试**
   - 更新 `backend/tool/src/test/java/com/dataagent/tool/ToolSchemaContractTest.java` 中对 `read_skill` 参数的契约断言：全部属性 `Set.of("skill_name", "reference")`，必填属性 `Set.of("skill_name")`。
   - 在 `ExtensionLayerTest` 或新增专门测试中覆盖：读取存在的 `reference`、不存在的 `reference` 报错、尝试 `../` 路径穿越被白名单拒绝、未配置 `references/` 目录的 Skill 正常读取 `SKILL.md`。

---

### 5.2 Skill 改名与目录结构

将原 `skills/dbt-metric-query/` 迁移并重构为 `skills/dbt-mql-query/`：

```text
skills/dbt-mql-query/
├── SKILL.md
└── references/
    ├── dbt-asset-derivation.md
    ├── intent-to-mql.md
    ├── mql-examples.md
    └── dataset-sql-fallback.md
```

#### `SKILL.md`（主干流程，控制在 ~70–90 行）
- **Front Matter**：
  - `name: dbt-mql-query`
  - `description`：基于绑定 Git 仓库的 dbt 语义模型资产，完成资产筛选、查询意图构建（用户取数或数据分析自主生成）与 MQL（`query_metrics`）参数组装和执行；仅在 MQL 无法表达明细或自定义关联时按兜底流程使用 `query_sql`。
- **主体结构**：
  1. **何时使用与角色边界**：
     - 查已发布指标的数值、趋势、排名、对比、解释 SQL，或数据分析中由模型自主发起的假设验证查询，统一走本 Skill 的 MQL 主干。
     - 仅盘点资产/解释公式用 `dbt-asset-discovery`；需要做变化拆解与归因结论用 `dbt-metric-analysis`（并在取数阶段调用本 Skill）。
  2. **四步 MQL 主干流程**：
     - **Step 1：分析 dbt 已有模型定义** — 用 `git_list` / `git_search` / `git_read` 核对目标分支的指标 YAML 与语义模型（需要推导复杂指标/跨模型维度路径时，按 `dbt-asset-derivation.md` 指引执行）。**若用户仅询问某指标可按哪些维度分组或筛选，完成本步推导即可直接作答，无需 `environmentId` 也不进入后续步骤。**
     - **Step 2：筛选本次所需资产** — 从仓库资产中挑出与当前问题或分析假设直接匹配的指标查询名、聚合日期、可到达维度路径和固定过滤条件；区分口径相近的候选指标（如下单日成交额 vs 退款日退款额）。
     - **Step 3：明确或生成查询意图** — 无论意图来自用户直给还是 LLM 自主分析，在组装参数前先落清 5 要素：
       - **行粒度**（结果的一行代表什么）；
       - **指标集合**（单指标 / 多指标并排 / 比率分子分母 / 总体去重单查）；
       - **时间范围与粒度**（起止时间、业务时区、是否按时间桶拆行）；
       - **过滤范围**（参与计算的限定条件）；
       - **排序与条数**（Top N、时间序、并列次排序）。
       - **自主分析组织查询意图的 4 条硬规则**：
         - 同期/环比/多期对比：保持相同 `environmentId`、`expectedBuildId`、指标、业务时区和过滤范围，仅切换时间窗；
         - 下钻归因：先查总体再按单一候选维度拆行，确认无截断（`resultTruncated == false`）后再与总体对账；
         - 非可加指标（去重人数、比率/客单价）：需要总体值时必须单独组织一次无 `groupBy` 查询，不能对分组结果直接求和或平均；
         - 探索验证前先核对资产边界，缺少所需维度或指标时直接说明证据缺口，不编造维度路径。
     - **Step 4：组装并执行 MQL（`query_metrics`）** — 读取 `intent-to-mql.md` 将 5 要素映射为合法的 `query_metrics` JSON 参数并执行（需要查看典型或组合查询写法时读 `mql-examples.md`）。
  3. **回执核对与硬性约束**：
     - `environmentId`（UUID）与 `metrics` 必填；不猜环境 UUID，不拿 Git 分支代替。
     - 续查沿用 `scope.buildId` 作为 `expectedBuildId`；遇到 `DEPLOYMENT_CHANGED` 核对新版本并重做对比查询。
     - 遇到 401 提示更新令牌；遇到 403 或维度未核实直接停止，**禁止擅自切到 `query_sql`**。
     - 确认属于 MQL 无法表达的明细/自定义关联需求时，先读 `dataset-sql-fallback.md` 再调用 `query_sql`。
  4. **参考文档索引表**：列出 4 份参考文档的纯文件名（不带 `references/` 前缀）与适用触发时机，引导模型按需调用 `read_skill(skill_name="dbt-mql-query", reference="<文件名>")`。

#### 4 份 `references/` 参考文档职责
1. **`references/dbt-asset-derivation.md`（dbt 资产解析与维度路径推导）**
   - 如何从仓库读取 `dbt_project.yml`、模型目录与 YAML，保持同一 `commitSha`（草稿需单独标明）。
   - 新版 YAML（`models[].metrics`、`columns[].dimension`、`derived_semantics.dimensions`）与旧版 YAML（`metrics[].type_params.measure`、`semantic_models[]`）的定位与溯源方式。
   - 指标类型（简单、派生、比率、累计、转化）的基表追踪与固定过滤约束核对。
   - 本地维度路径（`<primary_entity>__<dimension>`）、跨模型实体跳接规则与基数防放大原则、时间维度路径（`metric_time__<native_grain>` 与业务日期）以及多指标共享/对齐判断。
2. **`references/intent-to-mql.md`（查询意图 → MQL 参数协议映射与回执解读规范）**
   - 聚焦“已明确的 5 要素查询意图 → 合法 `query_metrics` JSON 参数”的字段语义、映射规则与校验约束：`environmentId`、`expectedBuildId`、`metrics`、`mode`（`QUERY` / `EXPLAIN`）、`startTime` / `endTime`（带偏移 ISO 8601）、`groupBy`（共享 `dimension` + `grain` / 跨指标 `name` + `bindings`）、`filters`（`=`, `!=`, `>`, `>=`, `<`, `<=`, `IN` 与值类型要求）、`orderBy`（`fieldId` 取值规则与次排序）、`limit`（1–10000）。
   - 说明多期对比、下钻归因、非可加总体查询在参数层面的具体落法（如 `expectedBuildId` 透传、无 `groupBy` 总体请求、按 `resultTruncated` 判断拆解完整性）。
   - 回执解读规范（`columns`/`rows`、`normalizedTimeRange`、`scope.businessTimezone`、空结果 vs `null` vs `0`、`resultTruncated`）。
3. **`references/mql-examples.md`（典型场景与自主分析 MQL 示例）**
   - 保留并优化原有 4 类经典示例（总量、趋势、排名 Top N、跨指标 `bindings` 对齐）。
   - 新增 2 类 LLM 自主分析场景示例：
     - **SQL 解释模式**（`mode: "EXPLAIN"` 核对口径）；
     - **两期对比 + 维度下钻归因组合查询**（展示如何固定 `expectedBuildId` 连续发起总体与拆解查询）。
4. **`references/dataset-sql-fallback.md`（只读 `query_sql` 兜底流程）**
   - 承接原 `dbt-metric-query` 中“从仓库模型生成数据集查询”的完整 5 步规则：物化模型与 `alias` 核对、禁止查询 `ephemeral`、只读 StarRocks `SELECT`、`query_sql` 参数与 `expectedBuildId`、`commitSha` 与回执核对。

---

### 5.3 跨 Skill 引用同步更新

改名后需同步更新以下 4 个 Skill 中所有 `dbt-metric-query` 引用为 `dbt-mql-query`：
- `skills/dbt-asset-discovery/SKILL.md`（第 13、16 行）
- `skills/dbt-metric-analysis/SKILL.md`（第 3、9、13 行，并可简短呼应“自主生成查询意图时通过 `dbt-mql-query` 组装 MQL”）
- `skills/dbt-model-development/SKILL.md`（第 13 行）
- `skills/metricflow-metric-development/SKILL.md`（第 15 行）

---

## 6. 留给实施者的事项与验收标准

- **代码实现**：按 5.1 节修改 `FileSystemSkillRegistry`、`ReadSkillTool`、`SkillCatalogInterceptor` 与相关测试，遵守 `AGENTS.md`（不用 `var`、不写防御性冗余代码）。
- **文档编写**：按 5.2 与 5.3 节迁移并编写 `skills/dbt-mql-query/` 与更新 4 个关联 Skill，删除旧目录 `skills/dbt-metric-query/`。
- **验收**：
  1. `mvn test`（至少覆盖 `tool` 与 `runtime` 模块）全部通过，含新增的 `reference` 读取、白名单防越权、缺失报错等单测；
  2. 全局搜索 `dbt-metric-query` 在 `skills/` 和 `backend/` 中无残留无效引用；
  3. `skills/dbt-mql-query/SKILL.md` 中列出的每一份 `references/*.md` 均存在且能被 `FileSystemSkillRegistry` 正常发现和读取。
