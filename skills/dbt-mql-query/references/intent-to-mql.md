# 查询意图到 MQL（`query_metrics`）参数映射与回执规范

本参考文档用于在 `dbt-mql-query` 的 Step 4 中，将已落清的 5 要素查询意图准确组装为合法的 `query_metrics` JSON 参数，并规范解读工具回执。

## 1. 核心字段与 Schema 约束

`query_metrics` 顶层不允许未声明字段（`additionalProperties: false`），完整字段约定如下：

| 字段 | 必填 | 类型与约束 | 业务含义与填写要点 |
| --- | --- | --- | --- |
| `environmentId` | 是 | UUID 字符串 | 目标部署环境 UUID。只有环境名时向用户确认，禁止猜测或用 Git 分支替代。 |
| `expectedBuildId` | 否 | UUID 字符串 | 固定同一次分析所用的构建版本。首次查询省略；续查沿用上次回执的 `scope.buildId`。 |
| `metrics` | 是 | 非空字符串数组（1–100 项） | dbt 指标查询名列表，如 `["sales_amount"]`。 |
| `mode` | 否 | `"QUERY"` \| `"EXPLAIN"` | 默认 `"QUERY"` 返回数据；用户要查看生成的 SQL 时保持其余条件不变，改为 `"EXPLAIN"` 并读取 `sql`。 |
| `startTime` / `endTime` | 否 | 带时区偏移的 ISO 8601 字符串 | 限定查询时间范围，如 `"2026-11-01T00:00:00+08:00"`。只给起点或终点时保留单侧边界；未限定期间时省略。相对时间（如“上月”）先按业务时区换算自然边界。 |
| `groupBy` | 否 | 数组（最多 100 项） | 决定结果行粒度，求总体时省略。支持**共享维度项**与**跨指标绑定项**两种写法（见下节）。 |
| `filters` | 否 | 数组（最多 100 项） | 限定参与计算的记录，各项共同生效（AND）。每项含 `dimension`、`operator`、`value`。 |
| `orderBy` | 否 | 数组（最多 100 项） | 每项含 `fieldId` 与 `direction`（`"ASC"` 或 `"DESC"`）。 |
| `limit` | 否 | 整数（1–10000） | 默认 1000。前 N 名 / 后 N 名配合 `orderBy` 使用。 |

## 2. `groupBy`、`filters` 与 `orderBy` 精细规则

### `groupBy` 两种结构（互斥）
1. **共享维度**：`{"dimension": "<完整路径>", "grain": "<可选时间粒度>"}`
   - 用于单指标或所有指标共享同一维度路径的场景。
   - 按时间桶拆行时，`dimension` 填原生时间路径（如 `metric_time__day`），再填汇总粒度 `grain`（如 `"month"`）。
2. **跨指标对齐绑定**：`{"name": "<输出列名>", "bindings": {"<metric_name>": {"dimension": "<路径>", "grain": "<可选>"}}}`
   - `name` 必须匹配 `^[a-z][a-z0-9_]{0,62}$` 且唯一。
   - `bindings` 的键必须覆盖 `metrics` 中的**全部**指标查询名。
   - 对齐时间维度时，各指标侧都选时间维度并显式使用相同 `grain`。

### `filters` 运算符与值类型
- `operator` 仅允许：`"="`、`"!="`, `">"`、`">="`、`"<"`、`"<="`、`"IN"`。
- `operator == "IN"` 时：`value` 必须是长度 1–100 的数组，元素为 `string`、`number` 或 `boolean`。
- 其他比较运算符：`value` 必须是单个 `string`、`number` 或 `boolean`（不能传数组）。
- 按真实维值保留类型，不要把数字或布尔值强转成错误类型。

### `orderBy` 的 `fieldId` 取值
- 按指标排序：填指标查询名（如 `"sales_amount"`）。
- 按共享分组排序：填该分组的 `dimension` 路径（如 `"metric_time__day"`）。
- 按绑定分组排序：填该绑定分组的 `name`（如 `"province"`）。
- 取 Top N / 后 N 名需要稳定结果时，加分组键作为并列时的次排序。

## 3. 自主分析意图在参数层的落法

- **多期对比**：首次请求拿到 `scope.buildId` 后，后续基期/对比期请求必须传 `expectedBuildId`，且仅改动 `startTime` / `endTime`，保持 `environmentId`、`metrics`、时区偏移和 `filters` 一致。
- **下钻归因**：总体请求省略 `groupBy`；下钻请求带上同一 `expectedBuildId` 与单一维度 `groupBy`，按变化或规模排序；若回执 `resultTruncated == true`，提高 `limit`（最高 10000）或明确说明拆解未覆盖全量分组，不要拿截断结果硬凑总体对账。
- **非可加指标总体**：去重人数、比率、客单价等指标即使已经查了分组明细，仍需单独发一次省略 `groupBy` 的请求获取平台计算的总体值。

## 4. 回执解读规范

- 按 `columns` 的列顺序和类型解释每一行 `rows`。
- 结合 `normalizedTimeRange` 与 `scope.businessTimezone` 说明实际生效的查询期间与时区。
- 严格区分**空结果（0 行）**、**空值（`null`）**与**数值 `0`**，不要混为一谈。
- `resultTruncated` 为 `true` 时，必须向用户说明仅返回了部分数据。
- 遇到 `DEPLOYMENT_CHANGED` 时，核对新生效构建和源码版本，并在新构建上重做需要相互比较的查询，不混合新旧构建的结果。
