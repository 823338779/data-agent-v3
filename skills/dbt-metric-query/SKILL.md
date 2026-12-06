---
name: dbt-metric-query
description: 查询已发布的 dbt 业务指标，或为总量、趋势、排名、跨指标对比设计 query_metrics 参数、查看查询 SQL 时使用。
---
# 用已发布的 dbt 指标回答业务问题

先写清结果的一行代表什么。例如“华东每月成交额”中，华东限定参与计算的记录，月份决定一行的粒度，成交额决定每行的数值。由这句话分别确定 `filters`、`groupBy`、`metrics`。用户只要参数时，给出参数并标明待补项；要求取数时，通过本地工具 `query_metrics` 提交参数对象。工具负责用当前账号访问平台 REST 接口。

## 确定环境、指标与构建

- **`environmentId`、`metrics` 必填。** 前者是用户指定环境的 UUID，后者是一个或多个 dbt 指标查询名，例如 `["sales_amount"]`。已有确切查询名可直接使用。只有业务词时，在账号绑定仓库的指定分支用 `git_search`、`git_read` 核对指标 YAML 的名称、定义、单位和业务日期。例如“成交额”与“成功退款金额”可能分别按下单日和退款发生日统计。若两种口径都符合，说明差别再问。缺环境 UUID 时向用户索取。
- **`expectedBuildId` 固定同一次分析所用的版本。** 首次只知道环境和指标名时可省略。若按某构建选过维度，直接用该构建 UUID。续查沿用上次结果的 `scope.buildId`。Git 分支和提交 SHA 用于核对源码；实际数值取自平台的生效构建。
- **`mode` 决定返回内容。** 取数默认 `QUERY`。用户要看同一查询生成的 SQL 时保留指标、分组、时间和过滤条件，将模式改为 `EXPLAIN`，读取 `sql`。

## 把业务条件写成参数

| 用户的意思 | 如何填写 | 容易改变口径的细节 |
| --- | --- | --- |
| 整段期间、按月看 | `startTime`、`endTime` 限定期间，传带偏移的 ISO 8601 时间戳。按月看另加时间维度分组及 `grain: "month"`。 | “上月”先按业务时区换算自然月。“上月总额”只需时间范围。只给起点或终点时保留单侧边界；用户未限定期间时省略两项。 |
| 按什么拆行 | `groupBy` 的每项为 `{"optionId":"…"}`，时间分组再从该选项的 `granularities` 中选粒度。 | 按省份需要区分买家省份和店铺省份；求总额时省略分组。 |
| 只算哪些记录 | `filters` 的每项填 `optionId`、`operator`、`value`。条件共同生效；同一维度多个备选值可用 `IN`。 | 操作符从该维度的 `operators` 选。`IN` 传非空数组，其他比较传单个值；按真实维值保留字符串、数字或布尔类型。按店铺 ID 筛选时传原始键。 |
| 最高、最低、按时间顺序 | `orderBy` 各项填 `fieldId` 和 `ASC` 或 `DESC`。对指标排序用查询名，对共享分组排序用其 `optionId`，对绑定分组排序用其 `name`。 | 前 N 名同时指定指标降序和 `limit: N`；后 N 名用升序。需要稳定挑出 N 行时加分组键作为并列时的次排序。默认最多 1000 行，`limit` 可填 1–10000。 |

**维度选项来自哪里。** 共享分组和过滤都使用当前构建、**完整指标集合**对应的维度选项。核对 `displayName`、`semanticModelName` 和 `dimensionType`，选择有使用权的项并原样复制 `optionId`。dbt YAML 能说明关联路径，无法提供这个构建绑定的选项 ID。当前聊天工具没有维度发现入口；若上下文缺选项，请用户提供平台中该构建和指标集合的可用维度。具备平台 REST 访问权的调用方可用 `POST /api/dbt/builds/{buildId}/available-dimensions`，请求体如 `{"metrics":["sales_amount"]}`。获取选项前保留所需分组和筛选；不能用全量合计代答。

## 参数示例

下列 UUID 仅用于教学，尖括号标记需要从对应构建复制的选项 ID。以下时间示例假定业务时区为上海，按自然日统计。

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
  "expectedBuildId": "00000000-0000-4000-8000-000000000011",
  "metrics": ["sales_amount"],
  "startTime": "2026-10-01T00:00:00+08:00",
  "endTime": "2026-12-31T23:59:59+08:00",
  "groupBy": [{"optionId": "<成交时间选项>", "grain": "month"}],
  "filters": [{"optionId": "<店铺省份选项>", "operator": "IN", "value": ["上海", "江苏"]}],
  "orderBy": [{"fieldId": "<成交时间选项>", "direction": "ASC"}]
}
```

**排名。“2026 年 11 月成交额最高的三个渠道。”** 每个渠道一行，按成交额降序，金额相同时按渠道键升序。

```json
{
  "environmentId": "00000000-0000-4000-8000-000000000001",
  "expectedBuildId": "00000000-0000-4000-8000-000000000011",
  "metrics": ["sales_amount"],
  "startTime": "2026-11-01T00:00:00+08:00",
  "endTime": "2026-11-30T23:59:59+08:00",
  "groupBy": [{"optionId": "<销售渠道选项>"}],
  "orderBy": [
    {"fieldId": "sales_amount", "direction": "DESC"},
    {"fieldId": "<销售渠道选项>", "direction": "ASC"}
  ],
  "limit": 3
}
```

**跨指标。“按省并排看买家贡献的成交额和店铺发生的退款额。”** 两个指标沿不同实体取得省份，需要分别按单个指标取维度选项，再用 `bindings` 对齐到同一输出列。绑定键必须覆盖 `metrics` 的全部查询名。`name` 为唯一的输出列名，如 `province`。若对齐月份，两侧都选时间维度并显式使用相同粒度。若指标本来就共享同一业务维度，只需一个共享 `optionId`。

```json
{
  "environmentId": "00000000-0000-4000-8000-000000000001",
  "expectedBuildId": "00000000-0000-4000-8000-000000000011",
  "metrics": ["sales_amount", "successful_refund_amount"],
  "groupBy": [{
    "name": "province",
    "bindings": {
      "sales_amount": {"optionId": "<成交额的买家省份选项>"},
      "successful_refund_amount": {"optionId": "<成功退款金额的店铺省份选项>"}
    }
  }],
  "orderBy": [{"fieldId": "province", "direction": "ASC"}]
}
```

## 读回执与续查

按 `columns` 的顺序解释每行 `rows`，结合 `normalizedTimeRange` 和 `scope.businessTimezone` 说明实际期间。空结果、空值与数值零分别表达；`resultTruncated` 为真时说明只返回了部分行。需要全期去重人数、客单价等总体指标时，另查一次无分组的结果，直接使用平台的指标口径。

遇到 `DEPLOYMENT_CHANGED`，上一构建的选项和结果只适用于上一版本。在新构建重新确认指标及维度选项，再重做需要相互比较的查询。遇到 401 请用户在账号设置中更换平台登录令牌；403 则说明所需的资产或查询权限。
