# 只读数据集 SQL（`query_sql`）受控兜底流程

## 适用边界

仅当确认需求属于 **MQL（`query_metrics`）本身无法表达**的读数场景时，才允许进入本兜底流程：
- 订单逐行明细查询；
- 自定义关联两个或多个数据集；
- 自定义投影字段或语义层未定义的临时计算。

**禁止进入本流程的情况**：
- `query_metrics` 返回 403 或明确权限拒绝；
- 指标或维度路径尚未在 Git 仓库核实清楚；
- 已定义指标可以直接通过 `query_metrics` 表达的统计、趋势、排名或对比。

## 五步执行流程

1. **确认环境与源码版本**
   确认用户的部署环境 UUID 及对应分支。在账号绑定的仓库用 `git_list` 找到 `dbt_project.yml` 和模型目录，用 `git_search` 定位模型，用 `git_read` 读取模型 SQL、YAML 和影响物理名称的配置。核对各文件的 `commitSha`，记录用于推导的路径。草稿中的新增字段或模型必须在已部署版本中核实。
2. **核对物化关系与列定义**
   以模型最终投影和 YAML 声明核对列名、类型、粒度与业务日期。只查询已物化的模型，用生效的 dbt `alias` 或默认模型名作为关系名；`ref()`、`source()` 与 Jinja 属于建模源码，不能直接写入查询。确认部署的 catalog/schema 后才添加限定名。**临时模型（`ephemeral`）不能直接作为物理表**。动态宏或通配投影无法确认时，查找仓库中同版本的编译结果或明确说明缺少的依据。
3. **编写只读 StarRocks `SELECT`**
   按需使用 CTE、JOIN 或 UNION。用已核实的关联键及基数避免重复统计，显式投影所需列，按需求设置时间范围、过滤和排序。只引用已核实的 dbt 数据集，交由平台按当前账号执行权限检查。
4. **调用 `query_sql`**
   传入 `environmentId`、`sql` 和可选的 `limit`（1–10000，默认 1000）。例如已从仓库确认订单明细的物理别名为 `order_lines` 且包含 `order_id`、`line_id` 时，可提交 `SELECT order_id, line_id FROM order_lines ORDER BY order_id, line_id`。同一构建续查时传上次回执的 `buildId` 作为 `expectedBuildId`。
5. **核对回执与异常**
   核对回执的 `commitSha` 与源码提交是否一致；若不同，先核实发布版本定义再解释数值。按 `columns` 的列顺序和类型解释 `rows`，`resultTruncated` 为真时说明只返回了部分数据。遇到 `DEPLOYMENT_CHANGED` 核对新版本再重新查询；遇到权限拒绝向用户说明缺少的权限。
