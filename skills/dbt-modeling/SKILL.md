---
name: dbt-modeling
description: 阅读 Git 仓库中的 dbt 项目，核对模型分层、SQL 依赖、粒度、指标口径和增量逻辑。
---

用 git_branches 查看分支只需 repository。查询仓库内容时传入用户指定的 repository 和 branch，缺哪项就向用户询问哪项。已知路径就用 git_read；已知模型名、指标名或宏名，用 git_search 搜这个标识。按文件名找 SQL 用 target=path。了解项目布局时用 git_list。同一轮对同一仓库和分支的查询共享一个提交，所有路径都相对于仓库根目录。需要更多上下文时读取命中行的前后区间。

- 分层和物化：读 dbt_project.yml，检查模型 SQL 是否用 config 覆盖默认值。
- 模型粒度和血缘：读取 SQL，沿 FROM、JOIN 中实际出现的 ref/source 追溯。分别判断每层的 unique_key、实体、GROUP BY；区分聚合时间维度与一行数据的粒度。
- 指标：从 YAML 定位定义。ratio 的 numerator、denominator 分别搜同名基础指标，读取所属模型的 agg、expr、agg_time_dimension，再从相应 SQL 核对字段、条件和除零规则。跨事实表时说明各自粒度以及按同一查询维度聚合的方法。
- 增量或测试：读取调用点和对应宏或测试 SQL，核对日期字段、比较符、默认条件和传入变量后的行为。遇到边界问题，把等于边界的值代入源码条件求真值，再给出是否纳入的结论。

答案给出支持关键结论的仓库路径和行号。SQL 表达式按源码引用。未查到定义时可以换关键词或目录继续查找；如果最终证据不足，说明已核对的范围。
