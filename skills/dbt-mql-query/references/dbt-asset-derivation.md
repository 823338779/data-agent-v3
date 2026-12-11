# dbt 资产解析与维度路径推导

本参考文档用于在 `dbt-mql-query` 的 Step 1–2 中，从当前账号绑定的 Git 仓库核对 dbt 指标定义并推导可传入 `query_metrics` 的完整 MetricFlow 维度路径。

## 1. 仓库读取与版本一致性

1. 在目标分支用 `git_list` 定位 `dbt_project.yml` 和模型目录，用 `git_search` 定位指标及引用，用 `git_read` 读取对应的 `.yml` / `.yaml`。
2. 翻页规则：列表与搜索按 `data.nextOffset → offset` 续页，读文件按 `data.nextLine → startLine` 续读。
3. 核对所有读取文件属于同一 `commitSha`；若引用了尚未提交或草稿中的新增定义，必须单独标明。
4. 仅回答“某指标可按哪些维度分析”时，直接给出分支名、提交 `commitSha`、定义路径和推导出的维度清单，无需环境 UUID。

## 2. 新版与旧版 YAML 溯源

- **新版 YAML**：在 `models[].metrics`、`columns[].dimension`、`derived_semantics.dimensions` 中声明指标与维度。
- **旧版 YAML**：沿 `metrics[].type_params.measure` 找到对应的 `semantic_models[].measures` 及同一语义模型下的 `dimensions`。
- **复合指标追踪**：
  - 简单指标（simple）：直接定位所属语义模型。
  - 派生（derived）、比率（ratio）、累计（cumulative）、转化（conversion）指标：继续沿输入指标、分子/分母或基础事件追到事实语义模型，同时核对指标声明的时间窗口和固定过滤约束（filter）。

## 3. 本地维度与跨模型实体路径

1. **本地维度**：按事实模型的主实体（primary entity）与维度名拼接为 `<primary_entity>__<dimension>`，例如订单明细模型的 `order_item__sales_channel`。
2. **跨模型维度**：沿声明的实体角色逐跳核对同名实体（如外键实体连到维表主实体）和连接基数，例如订单的外键实体 `store` 连到店铺的主实体 `store`，得到 `store__province`。
3. **严格禁止的依据**：
   - 保留完整实体路径，不能省略实体前缀；
   - 物理列名、SQL 别名、仅存在外键但未声明维度、或可能放大事实行数的多对多/一对多关联，均不能作为维度路径依据。
4. **同名维度消歧**：当多个实体声明了同名维度（例如买家 `user__province` 与店铺 `store__province`）时，按业务含义选定；含义不明时先向用户确认要按哪种实体看。

## 4. 时间维度与多指标对齐

- **系统时间维度**：核对指标的聚合日期与原生粒度。例如按日建模的指标，其系统时间路径为 `metric_time__day`；即使按月汇总，**`dimension` 仍传 `metric_time__day`**，并另填 `grain: "month"`。
- **普通业务日期**：沿所属实体限定，例如 `order_item__order_date`。
- **多指标共享分组与筛选**：取所有参与指标都能到达且业务含义一致的维度路径。
- **多指标跨实体对齐**：当同名字段经过不同实体（如成交额按买家省份 `user__province`，退款额按店铺省份 `store__province`）时，在 `groupBy` 中使用 `name` + `bindings` 显式对齐到同一输出列。

## 5. 证据不足与平台拒绝

将核实的完整路径传入 `query_metrics` 的 `dimension` 字段，由平台按实际生效构建转换为平台 ID。若 Git 仓库中缺少建模定义或实体关系，直接指出缺失的文件与定义，不要猜测路径；若平台拒绝查询，核对生效构建对应的源码版本、实体角色声明以及当前账号权限。
