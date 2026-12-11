---
name: dbt-metric-query
description: 从绑定 Git 仓库的 dbt 模型确定查询口径。已发布指标的总量、趋势、排名、对比和 SQL 解释使用 query_metrics，数据集明细、自定义投影及关联取数使用 query_sql。
---
# 查询已发布的 dbt 指标与数据集

先确定用户需要哪种结果。已定义指标能表达的请求沿用下文的指标资产参数，包括分组、筛选和查看指标生成的 SQL。需要订单逐行明细、关联两个数据集、自定义字段或无法用指标参数表达的计算时，按下面的流程生成 SQL。用户只要查询语句或参数时直接给出，请求实际数据时再调用取数工具。

## 从仓库模型生成数据集查询

1. 确认用户的部署环境及对应分支。在账号绑定的仓库用 `git_list` 找到 `dbt_project.yml` 和模型目录，用 `git_search` 定位模型，用 `git_read` 读取模型 SQL、YAML 和影响物理名称的配置。核对各文件的 `commitSha`，记录用于推导的路径。草稿中的新增字段或模型需在已部署版本中核实。
2. 以模型最终投影和 YAML 声明核对列名、类型、粒度与业务日期。查询已物化的模型，用生效的 dbt `alias` 或默认模型名作为关系名；`ref()`、`source()` 与 Jinja 属于建模源码。确认部署的 catalog/schema 后才添加限定名。临时模型（ephemeral）不能直接作为物理表。动态宏或通配投影无法确认时，查找仓库中同版本的编译结果或明确缺少的依据。
3. 写一条只读 StarRocks `SELECT`，按需使用 CTE、JOIN 或 UNION。用已核实的关联键及基数避免重复统计，显式投影所需列，按用户要求设置时间范围、过滤和排序。只引用已经核实的 dbt 数据集，交由平台按当前账号执行权限检查。
4. 调用 `query_sql`，传 `environmentId`、`sql` 和可选的 `limit`（1–10000，默认 1000）。例如已从仓库确认订单明细的物理别名为 `order_lines` 且包含这两个字段时，可提交 `SELECT order_id, line_id FROM order_lines ORDER BY order_id, line_id`。用相同构建续查时传上次回执的 `buildId` 作为 `expectedBuildId`。
5. 核对回执的 `commitSha` 和源码提交。若不同，先核实发布版本的定义再解释数值。按 `columns` 中列的顺序和类型解释 `rows`，在 `resultTruncated` 为真时说明只返回了部分数据。遇到 `DEPLOYMENT_CHANGED`，核对新版本再重新查询。遇到权限拒绝时向用户说明缺少的权限。

## 设计指标资产查询

先写清结果的一行代表什么。例如“华东每月成交额”中，华东限定参与计算的记录，月份决定一行的粒度，成交额决定每行的数值。由这句话分别确定 `filters`、`groupBy`、`metrics`。用户只要参数时，给出参数并标明待补项；要求取数时，通过本地工具 `query_metrics` 提交参数对象。工具负责用当前账号访问平台 REST 接口。

已知环境和指标查询名时直接处理。仅盘点资产、查看已有口径或模型源码时用 `dbt-asset-discovery`；需要解释差异、量化各分组对总体变化的贡献时用 `dbt-metric-analysis`。

## 确定环境、指标与构建

- **`environmentId`、`metrics` 必填。** 前者是用户指定环境的 UUID，后者是一个或多个 dbt 指标查询名，例如 `["sales_amount"]`。已有确切查询名可直接使用。只有业务词时，在账号绑定仓库的指定分支用 `git_search`、`git_read` 核对指标 YAML 的名称、定义、单位和业务日期。例如“成交额”与“成功退款金额”可能分别按下单日和退款发生日统计。若两种口径都符合，说明差别再问。只有环境名称时不要猜 UUID，也不要拿 Git 分支代替，向用户确认环境 UUID。环境匹配多个构建时，当前工具不能按仓库或分支消歧，`expectedBuildId` 也不能挑选构建；请用户确认一个能唯一定位生效构建的环境，未确认前不重试。
- **`expectedBuildId` 固定同一次分析所用的版本。** 首次查询可省略。续查沿用上次结果的 `scope.buildId`。Git 分支和提交 SHA 用于核对源码，实际数值取自平台的生效构建。
- **`mode` 决定返回内容。** 取数默认 `QUERY`。用户要看同一查询生成的 SQL 时保留指标、分组、时间和过滤条件，将模式改为 `EXPLAIN`，读取 `sql`。

## 从 Git YAML 推导维度

用户只问“能按什么维度分析”时，直接用 Git 工具回答，无需环境 UUID。分组或按维度筛选取数时，先完成相同的推导。没有维度筛选的总量查询可直接执行。

1. 在当前账号绑定的仓库和目标分支，用 `git_list` 核对 `dbt_project.yml` 和模型目录，`git_search` 定位指标及其引用，`git_read` 读取对应的 `.yml` 或 `.yaml`。列表和搜索用 `data.nextOffset → offset`，读文件用 `data.nextLine → startLine` 续读；核对各文件属于同一提交。回答维度清单时给出分支、提交和定义路径；草稿单独标明。
2. 从简单指标找到所属语义模型。新版 YAML 在 `models[].metrics`、`columns[].dimension`、`derived_semantics.dimensions` 中声明指标和维度；旧版沿 `metrics[].type_params.measure` 找到 `semantic_models[].measures` 及同模型的 `dimensions`。派生、比率、累计和转化指标继续沿输入指标、分子分母或基础事件追到事实模型，同时核对指标的时间和固定过滤约束。
3. 按模型的主实体及维度名写出本地路径，例如订单明细的 `order_item__sales_channel`。跨模型沿声明的实体角色逐跳核对同名实体和连接基数，例如订单的外部实体 `store` 连到店铺的主实体，得到 `store__province`。保留完整实体路径；物理列、SQL 别名、仅有的外键或可能放大事实行数的关联不能作为维度依据。买家和店铺都声明省份时，按用户的业务含义选定路径，含义不明时询问要按哪种省份看。
4. 多指标共享分组及筛选取各指标都能到达且含义一致的路径；同名字段经过不同实体时，可按用户要求用 `bindings` 显式对齐分组。时间维度核对聚合日期和原生粒度。例如按日建模的指标，其系统时间路径为 `metric_time__day`，按月汇总仍传这条路径，并另填 `grain: "month"`。普通业务日期沿实体限定，如 `order_item__order_date`。

把核实的路径传入 `query_metrics` 的 `dimension` 字段，由工具按实际构建转换为平台 ID。若 Git 没有足够的建模依据，指出缺少的定义或关系；平台拒绝查询时核对源码版本、实体角色及查询权限。保留用户要求的分组和筛选。

## 把业务条件写成参数

| 用户的意思 | 如何填写 | 容易改变口径的细节 |
| --- | --- | --- |
| 整段期间、按月看 | `startTime`、`endTime` 限定期间，传带偏移的 ISO 8601 时间戳。按月看另加时间维度分组及 `grain: "month"`。 | “上月”先按业务时区换算自然月。“上月总额”只需时间范围。只给起点或终点时保留单侧边界；用户未限定期间时省略两项。 |
| 按什么拆行 | `groupBy` 的每项填 `dimension`，按时间分组可另填 `grain`。 | 按省份需要区分买家省份和店铺省份；求总额时省略分组。 |
| 只算哪些记录 | `filters` 的每项填 `dimension`、`operator`、`value`。条件共同生效；同一维度多个备选值可用 `IN`。 | `IN` 传非空数组，其他比较传单个值；按真实维值保留字符串、数字或布尔类型。 |
| 最高、最低、按时间顺序 | `orderBy` 各项填 `fieldId` 和 `ASC` 或 `DESC`。对指标排序用查询名，对共享分组用其 `dimension` 路径，对绑定分组用其 `name`。 | 前 N 名同时指定指标降序和 `limit: N`；后 N 名用升序。需要稳定挑出 N 行时加分组键作为并列时的次排序。默认最多 1000 行，`limit` 可填 1–10000。 |

## 参数示例

下列环境 UUID 仅用于教学。示例使用电商模型声明的实体角色，业务时区为上海，按自然日统计。

**总量。“2026 年 11 月成交额是多少？”** 返回整个期间的成交额。首次查询已知环境和指标名即可。

```json
{
  "environmentId": "00000000-0000-4000-8000-000000000001",
  "metrics": ["sales_amount"],
  "startTime": "2026-11-01T00:00:00+08:00",
  "endTime": "2026-11-30T23:59:59+08:00"
}
```

**趋势。“看 2026 年第四季度上海、江苏两地店铺合计的月度成交额。”** 每个月一行。省份用过滤，月份用分组。若要两省各自的趋势，再把店铺省份加入分组，每个省份每个月一行。

```json
{
  "environmentId": "00000000-0000-4000-8000-000000000001",
  "metrics": ["sales_amount"],
  "startTime": "2026-10-01T00:00:00+08:00",
  "endTime": "2026-12-31T23:59:59+08:00",
  "groupBy": [{"dimension": "metric_time__day", "grain": "month"}],
  "filters": [{"dimension": "store__province", "operator": "IN", "value": ["上海", "江苏"]}],
  "orderBy": [{"fieldId": "metric_time__day", "direction": "ASC"}]
}
```

**排名。“2026 年 11 月成交额最高的三个渠道。”** 每个渠道一行，按成交额降序，金额相同时按渠道键升序。

```json
{
  "environmentId": "00000000-0000-4000-8000-000000000001",
  "metrics": ["sales_amount"],
  "startTime": "2026-11-01T00:00:00+08:00",
  "endTime": "2026-11-30T23:59:59+08:00",
  "groupBy": [{"dimension": "order_item__sales_channel"}],
  "orderBy": [
    {"fieldId": "sales_amount", "direction": "DESC"},
    {"fieldId": "order_item__sales_channel", "direction": "ASC"}
  ],
  "limit": 3
}
```

**跨指标。“按省并排看买家贡献的成交额和店铺发生的退款额。”** 两个指标沿不同实体取得省份，用 `bindings` 对齐到同一输出列。绑定键必须覆盖 `metrics` 的全部查询名。`name` 为唯一的输出列名，如 `province`。若对齐月份，两侧都选时间维度并显式使用相同粒度。若指标共享同一业务维度，可直接按该路径分组。

```json
{
  "environmentId": "00000000-0000-4000-8000-000000000001",
  "metrics": ["sales_amount", "successful_refund_amount"],
  "groupBy": [{
    "name": "province",
    "bindings": {
      "sales_amount": {"dimension": "user__province"},
      "successful_refund_amount": {"dimension": "store__province"}
    }
  }],
  "orderBy": [{"fieldId": "province", "direction": "ASC"}]
}
```

## 读回执与续查

按 `columns` 的顺序解释每行 `rows`，结合 `normalizedTimeRange` 和 `scope.businessTimezone` 说明实际期间。空结果、空值与数值零分别表达；`resultTruncated` 为真时说明只返回了部分行。需要全期去重人数、客单价等总体指标时，另查一次无分组的结果，直接使用平台的指标口径。

- 遇到 `DEPLOYMENT_CHANGED`，核对新生效构建和对应源码，再在同一新构建上重做需要相互比较的查询，不能混合新旧结果。
- 遇到 401，提示用户在账号设置中更新平台令牌；遇到 403 或明确权限拒绝，停止本次取数并说明待确认的权限，不切换到 `query_sql`。
- 维度路径未核实、版本未对上或请求不明确时，先补足证据，仍无法确认就提问或说明阻塞。只有在确认是指标参数本身无法表达的读数需求，且已核实数据集、字段、关联粒度与对应发布版本时，才按本技能的只读 SQL 流程处理。
