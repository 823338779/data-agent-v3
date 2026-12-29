# Nemotron 3.5 Embed 1B 的检索配置与索引迁移

**业务迁移尚未执行。** 新版应用为文档向量输入加 `passage: `，为问题向量输入加 `query: `。文档沿用原切片，每块按文档名、标题路径、正文的顺序拼接，非空标题各占一行。前缀只发给向量服务。BM25 仍用原问题检索，分块正文、标题和权限字段不变。

新版使用 Nemotron 时，向量检索只查 `embedding_prefixed=true` 的分块。**如果先部署新版且仍指向旧索引，未重算的分块只能通过 BM25 命中。** 内容未变化的飞书文档可能跳过同步，重启应用不会自动重算存量向量。

## 迁移到独立新索引

1. 在仓库根目录打开 PowerShell。确认 `backend/app/src/main/resources/application.properties` 中的 `app.rag.elasticsearch.url` 和 `app.rag.embedding.base-url` 指向预期的环境，模型为 `nvidia/nemotron-3.5-embed-1b`，维度为 1024。在根目录 `.env` 或运行环境中配置 `OPENROUTER_API_KEY`。执行会把所有分块的文档名、标题路径及正文发给配置的向量服务，按当前配置为 OpenRouter，可能产生费用。
2. 暂停知识库写入和飞书同步，等待已发起的写入可检索。保持暂停直到完成切换和验证，避免快照之后的变化遗漏。
3. 以下命令显式运行 [NemotronIndexMigrationIT](../backend/app/src/test/java/com/dataagent/app/knowledge/NemotronIndexMigrationIT.java)。源索引只读，目标必须是未使用的新名称。普通 `mvn.cmd test` 不会触发迁移。

```powershell
mvn.cmd -pl backend/app -am '-Dsurefire.failIfNoSpecifiedTests=false' '-Dtest=NemotronIndexMigrationIT' '-Dnemotron.source=agent_knowledge_chunks' '-Dnemotron.target=agent_knowledge_chunks_nemotron_v1' test
```

4. 确认出现 `Verified … chunks` 和 `BUILD SUCCESS`。程序从 ES 快照按页读取，按原 ID 创建分块并核对总数和前缀标记数，不修改源索引、数据库或应用配置。如目标已存在，程序在请求向量前停止。中途失败时保留原索引和未完成的目标，排查后另取新目标名重新执行。
5. 以下为默认本地 ES 的只读核对命令，三个数应相同。以迁移时的实际源分块数为准。

```powershell
$es = 'http://127.0.0.1:9200'
(Invoke-RestMethod "$es/agent_knowledge_chunks/_count").count
(Invoke-RestMethod "$es/agent_knowledge_chunks_nemotron_v1/_count").count
(Invoke-RestMethod "$es/agent_knowledge_chunks_nemotron_v1/_count?q=embedding_prefixed:true").count
```

6. 验证通过后，将 `application.properties` 中的 `app.rag.elasticsearch.index-name` 设为 `agent_knowledge_chunks_nemotron_v1`，重新打包并部署应用。用知识库检索预览检查原先可命中的问题、同义改写和权限范围。确认有向量候选后再恢复写入。若切换验证失败，在恢复写入前将旧版应用和旧索引一起切回。恢复写入后若要回退，先处理两个索引的增量差异。

## 默认参数的依据

当前检索和预览都采用双 k，BM25 为 3，向量为 2，最低余弦相似度默认为 0.20。预览返回 `bm25RrfK` 和 `vectorRrfK` 两个字段，原来的单值 `rrfK` 已移除。切换 k 只改变排序，重算旧向量是为了使文档输入和查询前缀配套。

[原实验](../experiments/rrf-dual-k/README.md)放开门槛后，纯向量、共享 k 和双 k 的测试 Recall@5 分别为 99.07%、98.61% 和 99.07%。沿用旧门槛 0.55 时，加过前缀的纯向量只剩 0.93%。

后续固定共享 k=2，在 [72 道调参题](../experiments/rrf-dual-k/runs/20261213-defaults/threshold_dev.tsv)中选取仍达到最高 Recall@5 的最大门槛 0.20。此时 Recall@5 为 97.92%，平均每题进入融合的向量候选从 20 降到 12.36。这个选择有召回代价，同一批 [108 道测试题的离线回放](../experiments/rrf-dual-k/runs/20261213-defaults/threshold_test.tsv)中，共享 k 从 98.61% 降到 97.22%。

迁移演练使用 352 个合成分块和已保存的向量，逐条核对请求、ID、向量和元数据。下表在迁移后的本地 ES 实验索引上重查 BM25 和 kNN，用实验脚本融合，余弦门槛为 0.20。复用原测试题，未采集业务流量。

| 方案 | Recall@5 | MRR@5 | nDCG@5 |
|---|---:|---:|---:|
| BM25 | 75.46% | 68.86% | 68.24% |
| 纯向量 | 96.76% | 93.90% | 93.82% |
| 共享 k=2 | 96.76% | 83.49% | 86.43% |
| 双 k，BM25 为 3、向量为 2 | 96.76% | 90.20% | 91.01% |

对比离线回放，重建索引后 D54-6 的前五名少命中一条证据，解释了 97.22% 和 96.76% 的差异。两组 k 在 108 题上逐题召回率一致。采用双 k 后，首条命中从 77 题提升到 91 题，纯向量为 98 题。另有 6 道无答案题，两种融合方式均返回了候选，不能据此判断问题可回答。

[逐题排名](../experiments/rrf-dual-k/runs/20261213-defaults/es_cases.tsv) · [汇总](../experiments/rrf-dual-k/runs/20261213-defaults/es_metrics.tsv) · [迁移演练日志](../experiments/rrf-dual-k/runs/20261213-defaults/migration-smoke.log)

在 `experiments/rrf-dual-k` 目录执行 `python -B calibrate_threshold.py` 可用已保存的向量检索结果离线复算。保留本地合成索引 `agent_rrf_dualk_20261213-02_plain` 和 `agent_rrf_dualk_20261213-03_role` 时，执行 `python -B verify_defaults.py` 可重新查 ES 并生成上述逐题排名和汇总。两条 Python 命令都不会调用向量服务。
