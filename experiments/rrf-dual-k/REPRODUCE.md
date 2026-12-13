# 双 k 实验复现手册

## 从快照回放

在仓库根目录用 PowerShell 执行。离线只依赖 Python 和 NumPy，本轮用 Python 3.14.0、NumPy 2.4.6。不需要 ES、网络或密钥。命令会重建同名的派生表和图，原始 JSONL、向量和锁参记录保留。请使用普通 Python 模式，开启优化的 `-O` 会跳过断言。

```powershell
Set-Location experiments/rrf-dual-k
$env:PYTHONUTF8 = '1'
python -B -m unittest -v
python -B evaluate.py historic
python -B evaluate.py prepare 20261213-01
python -B evaluate.py tune 20261213-01
python -B evaluate.py test 20261213-01
python -B evaluate.py variants 20261213-01
python -B prefix_check.py 20261213-01
python -B plot_grid.py 20261213-01
python -B followup.py prepare 20261213-02
python -B followup.py tune 20261213-02
python -B followup.py test 20261213-02
python -B plot_grid.py 20261213-02
```

`prepare` 检查重复问题、按文档分组和标注分块范围，计算数据及方案的 SHA-256。调参阶段只从 dev 取排名，输入摘要会覆盖预先冻结的文档和题目文件。代码逐题检验离线 (60,60) 能重现 Java 预览的前五名。调参后把输入校验和与两种选参结果写入 `selection.json`。测试阶段校验锁参摘要，只计算预先约定的方法。对已封存的输入，内容变化会触发断言。此机制用于发现意外变更，不能替代独立评测人员。

如保留着本机 ES，可在同一目录只读核对每一条索引记录。

```powershell
python -B verify_es.py 20261213-01
python -B verify_es.py 20261213-02/plain
python -B verify_es.py 20261213-02/prefix
```

## 实际重新采集

从仓库根目录另开 PowerShell。需启动项目配置的 ES，配置项目原有的嵌入服务密钥。会向已配置的服务发送虚构实验文本并产生调用成本。以下命令用新的时间戳建目录和索引，保留既有索引。显式执行的三个 `*IT` 均在 [knowledge 测试包](../../backend/app/src/test/java/com/dataagent/app/knowledge/) 中。常规 `mvn.cmd test` 无需执行这些采集。

```powershell
$env:PYTHONUTF8 = '1'
$work = 'experiments/rrf-dual-k'
$run = Get-Date -Format 'yyyyMMdd-HHmmss'
function Invoke-RrfStep([string]$Script, [string]$Phase, [string]$Id) {
    Push-Location $work
    try {
        python -B $Script $Phase $Id
        if ($LASTEXITCODE -ne 0) { throw "$Script $Phase failed" }
    } finally { Pop-Location }
}
function Invoke-RrfCapture([string]$Method, [string]$Id) {
    mvn.cmd -pl backend/app -am '-Dsurefire.failIfNoSpecifiedTests=false' "-Dtest=$Method" "-Ddual.run=$Id" test
    if ($LASTEXITCODE -ne 0) { throw "$Method failed" }
}
Invoke-RrfStep evaluate.py prepare $run
Invoke-RrfCapture 'DualKCaptureIT#captureDev' $run
Invoke-RrfStep evaluate.py tune $run
Invoke-RrfCapture 'DualKCaptureIT#captureTest' $run
Invoke-RrfStep evaluate.py test $run
Invoke-RrfCapture 'DualKCaptureIT#variants' $run
Invoke-RrfStep evaluate.py variants $run
Invoke-RrfCapture 'EmbeddingPrefixIT#prefixes' $run
Push-Location $work
python -B prefix_check.py $run
python -B plot_grid.py $run
Pop-Location
```

后续实验固定复用归档 `20261213-01` 的前 280 对向量和切片，避免不同批次返回的微小偏差。即使刚刚生成了新的一轮，也会使用已归档的原始基准。可用以下命令重新采集扩充语料的部分和两种条件下的问题。

```powershell
$second = (Get-Date -Format 'yyyyMMdd-HHmmss') + '-followup'
Invoke-RrfStep followup.py prepare $second
Invoke-RrfCapture 'InputComparisonIT#compareDev' $second
Invoke-RrfStep followup.py tune $second
Invoke-RrfCapture 'InputComparisonIT#compareTest' $second
Invoke-RrfStep followup.py test $second
Push-Location $work
python -B plot_grid.py $second
Pop-Location
```

每个新实验用独立名称。如果 ES 建库被中断且已有部分文档，使用新的运行编号开始。已经完成建库且 `settings.json` 已写入时才用相同编号继续采集。复采可能随服务端模型版本、近似搜索和相同分数的排序变化。严格复现报告数值使用已保存的快照。

## 采集代码与版本校验

两次采集时仓库的 HEAD 为 `007cc78d`，手工文档的版本标识为空，切片与内存文档记录相互匹配。采集后工作区为手工文档增加了正文哈希校验。每轮 `source/` 中保留了采集时的代码，回放时使用原始锁文件逐项校验这些源文件与原始数据。新采集入口将内存记录和实际切片的文档哈希对齐，正文、嵌入输入和融合计算保持不变。原始锁、排名、切片、向量均未替换。

## 证据文件

|位置|内容|
|---|---|
|[baseline](baseline/)|上一轮的原始 `summary.md` 和 `details.tsv`，以及旧题二维回放。历史输入仍在 [retrieval](../../backend/app/src/test/resources/retrieval/)|
|[data](data/)|合成 Markdown、两个测试集及共享调参集。每个一级标题为文档名，独立传给切片器，二级标题和正文参与切片|
|[首轮](runs/20261213-01/) 与 [后续](runs/20261213-02/)|计划和输入校验、选参锁、测试锁、日志、256 组评分、热力图、按文档留一结果|
|`grid_details.tsv.gz`|解压后是 256 × 72 行调参集逐题前五和分数。测试集不扫描网格|
|`chunks.json`、`settings.json`、`E.f32`|切片全文、实际配置、入库向量。全为大端 float32，每行 1,024 维，顺序与切片一致。后续这三份文件位于 `plain/` 与 `prefix/` 子目录|
|`dev.jsonl`、`test.jsonl`|每行保存问题 ID、问题向量、Java 原始候选预览。候选含全文、两路原分数、余弦、名次和默认融合分。无名次的通道不计分|
|`*_metrics.tsv`、`*_details.tsv`、`*_cases.tsv`|按题型汇总、八种策略逐题 Top5、命中名次和变化。后续的主对比位于 `prefix/`|
|`*_coverage.tsv`、`*_frequency.tsv`、`*_paired.tsv`、`*_negative.tsv`|候选互补、重复分块频次、按文档配对区间、无答案非空率。后续的同名文件也在 `prefix/`|
|`*_exact*.tsv`|精确余弦对照。首轮按 0.55，后续使用开放的前 20。后续明细分放在两种输入目录中|
|`A.f32` 至 `D.f32`、`batch.f32`、`query.f32`、`passage.f32`|首轮输入消融文档向量、原问题批量向量、前缀问题及前缀文档向量。批量问题按 dev.tsv 顺序保存|
|`*_inputs.tsv`、`*_input_details.tsv`、`*_bm_ties.tsv`|后续两种输入和两种门槛的同题对照、逐题明细和 BM25 顺序差异|

简写 `D05#3` 表示文档序号 5 内的第 4 块。完整 ID 为 `UUID(int=5)#3`。D01–D36 为第一批业务文档，D37、D38 为长文干扰，D39 是旧字典，D40–D57 是第二批业务文档。新实验用完整分块 ID 融合，表中的简写仅供阅读。`-` 表示未入该路候选或该题无标注证据。无答案题没有相关性得分。
