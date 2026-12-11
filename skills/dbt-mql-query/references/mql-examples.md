# MQL（`query_metrics`）典型场景与自主分析示例

下列示例中的 `environmentId` 与 `expectedBuildId` 均为教学占位 UUID。示例假设电商语义模型声明了 `order_item`、`store`、`user` 实体角色，业务时区为上海（`+08:00`），按自然日建模。

## 1. 总量查询
**意图**：“2026 年 11 月成交额是多少？”（整个期间一行总体值，无分组）

```json
{
  "environmentId": "00000000-0000-4000-8000-000000000001",
  "metrics": ["sales_amount"],
  "startTime": "2026-11-01T00:00:00+08:00",
  "endTime": "2026-11-30T23:59:59+08:00"
}
```

## 2. 趋势查询
**意图**：“2026 年第四季度上海、江苏两地店铺合计的月度成交额。”（每月一行；省份用于过滤，月份用于分组；若需两省各自趋势则把 `store__province` 也加入 `groupBy`）

```json
{
  "environmentId": "00000000-0000-4000-8000-000000000001",
  "metrics": ["sales_amount"],
  "startTime": "2026-10-01T00:00:00+08:00",
  "endTime": "2026-12-31T23:59:59+08:00",
  "groupBy": [
    {"dimension": "metric_time__day", "grain": "month"}
  ],
  "filters": [
    {"dimension": "store__province", "operator": "IN", "value": ["上海", "江苏"]}
  ],
  "orderBy": [
    {"fieldId": "metric_time__day", "direction": "ASC"}
  ]
}
```

## 3. 排名 Top N
**意图**：“2026 年 11 月成交额最高的三个渠道。”（每个渠道一行，按成交额降序，并列时按渠道键升序稳定排序）

```json
{
  "environmentId": "00000000-0000-4000-8000-000000000001",
  "metrics": ["sales_amount"],
  "startTime": "2026-11-01T00:00:00+08:00",
  "endTime": "2026-11-30T23:59:59+08:00",
  "groupBy": [
    {"dimension": "order_item__sales_channel"}
  ],
  "orderBy": [
    {"fieldId": "sales_amount", "direction": "DESC"},
    {"fieldId": "order_item__sales_channel", "direction": "ASC"}
  ],
  "limit": 3
}
```

## 4. 跨指标 `bindings` 对齐
**意图**：“按省并排看买家贡献的成交额和店铺发生的退款额。”（两指标沿不同实体取省份，用 `bindings` 对齐到 `province`；`bindings` 必须覆盖 `metrics` 的全部指标名）

```json
{
  "environmentId": "00000000-0000-4000-8000-000000000001",
  "metrics": ["sales_amount", "successful_refund_amount"],
  "groupBy": [
    {
      "name": "province",
      "bindings": {
        "sales_amount": {"dimension": "user__province"},
        "successful_refund_amount": {"dimension": "store__province"}
      }
    }
  ],
  "orderBy": [
    {"fieldId": "province", "direction": "ASC"}
  ]
}
```

## 5. SQL 解释模式（`EXPLAIN`）
**意图**：核对“2026 年 11 月各渠道成交额”由语义层生成的 SQL，不执行取数。

```json
{
  "environmentId": "00000000-0000-4000-8000-000000000001",
  "metrics": ["sales_amount"],
  "mode": "EXPLAIN",
  "startTime": "2026-11-01T00:00:00+08:00",
  "endTime": "2026-11-30T23:59:59+08:00",
  "groupBy": [
    {"dimension": "order_item__sales_channel"}
  ]
}
```

## 6. 自主分析组合：两期对比 + 维度下钻归因
**意图**：分析“11 月相比 10 月成交额为什么下降”——先查 11 月总体拿到 `scope.buildId`（假设为 `00000000-0000-4000-8000-000000000099`），随后固定 `expectedBuildId` 查 10 月总体，再对两期按 `order_item__sales_channel` 下钻拆解并对账。

**查询 6a（本期总体，首次省略 `expectedBuildId`）**：
```json
{
  "environmentId": "00000000-0000-4000-8000-000000000001",
  "metrics": ["sales_amount"],
  "startTime": "2026-11-01T00:00:00+08:00",
  "endTime": "2026-11-30T23:59:59+08:00"
}
```

**查询 6b（基期总体，固定 `expectedBuildId`）**：
```json
{
  "environmentId": "00000000-0000-4000-8000-000000000001",
  "expectedBuildId": "00000000-0000-4000-8000-000000000099",
  "metrics": ["sales_amount"],
  "startTime": "2026-10-01T00:00:00+08:00",
  "endTime": "2026-10-31T23:59:59+08:00"
}
```

**查询 6c（本期按渠道下钻，固定 `expectedBuildId`，核对 `resultTruncated == false`；基期同理切回 10 月时间窗）**：
```json
{
  "environmentId": "00000000-0000-4000-8000-000000000001",
  "expectedBuildId": "00000000-0000-4000-8000-000000000099",
  "metrics": ["sales_amount"],
  "startTime": "2026-11-01T00:00:00+08:00",
  "endTime": "2026-11-30T23:59:59+08:00",
  "groupBy": [
    {"dimension": "order_item__sales_channel"}
  ],
  "orderBy": [
    {"fieldId": "sales_amount", "direction": "DESC"},
    {"fieldId": "order_item__sales_channel", "direction": "ASC"}
  ]
}
```
