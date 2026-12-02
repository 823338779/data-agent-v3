---
name: asset-discovery
description: 查询指标、维度、数据集清单和定义口径。
---

### 选择搜索范围

- 用户问“我有哪些指标”或“我能查哪些指标”，调用 `search_assets`，首页参数为 `{"assetTypes":["METRIC"],"access":"QUERYABLE"}`。
- 用户问“我有哪些维度”，首页参数为 `{"assetTypes":["DIMENSION"],"access":"QUERYABLE"}`。结果为空时，说明当前账号没有可查维度。用户指定要看整个环境目录时才切换到 `ALL`。
- 用户问“这个环境部署了哪些指标”，使用 `{"assetTypes":["METRIC"],"access":"ALL"}`。回答时区分目录收录和账号可查。维度用 `DIMENSION`，数据集用 `DATASET`。
- 用户给了指标名称或业务词并要查定义时，调用 `search_metrics`，例如 `{"keyword":"销售额"}`。平台环境由服务端启动配置指定。

### 读取并结束分页

1. 首页省略 `cursor`，可选的 `limit` 默认由工具决定。读取返回的 `items`。空列表也是有效结果，按当前筛选范围回答。
2. 只读取本轮同一搜索最近一次回执的 `nextCursor`。它为 `null` 时已到末页，立即用用户的语言汇总。它有值且需要下一页时，保留同一工具和筛选条件，把该值原样放入 `cursor`。已用过的游标再次出现时停止翻页，并说明列表可能不完整。
3. 游标失效时，保留筛选并删除整个 `cursor` 字段，从首页重新获取一次。按资产标识去重；同样的错误再次出现时，用已取得的结果回答并说明范围。

### 按问题读取详情

只列清单时用目录结果直接回答。查询某项指标的定义时，将匹配项的 `resourceId` 传给 `get_metric_definition`。查看可用维度时，将指标的 `queryName` 放入 `list_metric_dimensions` 的 `metrics` 数组。核对口径时用 `read_resource_source` 读取相应 `resourceId` 的源码，需要续读时将 `source.nextOffset` 传给 `offset`，回答中引用返回的相对路径。
