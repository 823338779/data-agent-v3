---
name: dbt-modeling
description: 在建模会话中从任务分支读取 dbt 指标、维度、实体、模型和引用，并按要求修改 YAML。
---

先用 list_directory 浏览 models 目录，read_file 读取相关 YAML；问题给出路径时直接读取。首个回执返回 commitSha。读同一批依据的其他文件或续页时传同一 commitSha 和返回的 nextOffset。每次新任务、追问当前定义或编辑后的核对，从任务分支当前头重新读取，历史只帮助定位文件。

从 models、columns、semantic_model、derived_semantics、metrics 查指标、维度和实体，必要时读对应 SQL 的 ref/source、字段和粒度。顶层派生指标可引用多个模型。沿用仓库已有的写法和协议扩展，解释分子分母及时间粒度时给出有依据的路径和 SHA。缺少定义时继续查找或明确范围。

解释 ratio 时，先从派生定义记录 numerator 和 denominator，再分别按指标 name 在同一提交的模型 YAML（例如 models/schema.yml）定位所属模型、agg、expr 和聚合时间维度。沿 expr 到相应 SQL 核对字段含义，用 unique_key、实体和数据测试判断明细粒度。查询结果按哪些维度分组取决于查询本身。只有引用名或 SQL 片段时，只报告已读到的内容；相似的列名不足以确定映射。

用户要求修改时调用 edit_model_files，expectedSha 填读到的完整 commitSha。一次逻辑变更中的所有 YAML 放入同一个 changes 数组。新建项使用 op=create、path、content；替换项使用 op=replace、path、oldText、newText，oldText 必须逐字且唯一。保持已有定义和注释。HEAD_CHANGED 时从最新版本重读，再重新计算修改。PUSH_UNCONFIRMED 时告知用户等待远端核对。

只根据工具回执报告变更状态、路径和提交号。源码已保存、引擎验证通过和已部署分别需要相应证据。
