"""用归档的候选与排名重算报告中的同题对照。只使用 Python 标准库，不连接外部服务。"""
import csv
import hashlib
import json
import math
import uuid
from collections import defaultdict
from pathlib import Path
from statistics import mean
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parent
BASE = "experiments/rrf-dual-k/"
RUN = "runs/20261213-02/"


def short(chunk):
    doc, index = chunk.split("#")
    return f"D{uuid.UUID(doc).int:02d}#{index}"


def read_table(archive, name):
    return list(csv.DictReader(archive.read(BASE + name).decode("utf-8-sig").splitlines(), delimiter="\t"))


def write_table(name, header, rows):
    path = ROOT / "数据" / "同题复算" / name
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("w", encoding="utf-8-sig", newline="") as f:
        out = csv.writer(f, delimiter="\t", lineterminator="\n")
        out.writerow(header.split())
        out.writerows(rows)


def fuse(bm, vec, kb, kv=2):
    scores = {c: 1 / (kb + r) for r, c in enumerate(bm, 1)}
    for r, c in enumerate(vec, 1):
        scores[c] = scores.get(c, 0) + 1 / (kv + r)
    return sorted(scores, key=scores.get, reverse=True)[:5]


def metrics(gold, top):
    ranks = [r for r, c in enumerate(top, 1) if c in gold]
    dcg = sum(1 / math.log2(r + 1) for r in ranks)
    ideal = sum(1 / math.log2(r + 2) for r in range(len(gold)))
    return (int(1 in ranks), int(bool(ranks)), int(len(ranks) == len(gold)),
            len(ranks) / len(gold), 1 / ranks[0] if ranks else 0, dcg / ideal)


def check_grid(archive):
    """使用原调参集和原有参数网格，补查 0.20 门槛下的参数稳定性。"""
    questions = read_table(archive, "data/dev.tsv")
    records = archive.read(BASE + RUN + "prefix/dev.jsonl").splitlines()
    dev = []
    for q, line in zip(questions, records, strict=True):
        record = json.loads(line)
        assert q["id"] == record["id"]
        if q["gold"] == "-":
            continue
        hits = record["report"]["candidates"]
        bm = sorted((h["bm25Rank"], h["chunkId"]) for h in hits if h["bm25Rank"])
        vec = sorted((h["vectorRank"], h["chunkId"]) for h in hits
                     if h["vectorRank"] and h["cosineSimilarity"] >= .20)
        dev.append((q["doc"], q["gold"].split(","), [c for r, c in bm], [c for r, c in vec]))
    assert len(dev) == 72
    scores = {}
    for pair in read_table(archive, RUN + "grid.tsv"):
        kb, kv = int(pair["kB"]), int(pair["kV"])
        scores[kb, kv] = [(doc, metrics(gold, fuse(bm, v, kb, kv))[3:]) for doc, gold, bm, v in dev]
    folds = []
    for excluded in ["全部", *sorted({row[0] for row in dev})]:
        grid = [(b, v, *map(mean, zip(*(s for doc, s in rows if doc != excluded))))
                for (b, v), rows in scores.items()]
        if excluded == "全部":
            write_table("门槛020网格.tsv", "kB kV Recall@5 MRR@5 nDCG@5", grid)
        grid.sort(key=lambda t: (-t[2], -t[4], abs(t[0]-t[1]), abs(t[0]-60)+abs(t[1]-60), t[0], t[1]))
        shared = next(t for t in grid if t[0] == t[1])
        folds.append((excluded, shared[0], *grid[0][:2], sum(t[2] == grid[0][2] for t in grid)))
    write_table("门槛020选参.tsv", "留出文档 共享k kB kV 最高召回并列数", folds)


def replay(archive):
    questions = read_table(archive, "data/holdout.tsv")
    gold = {q["id"]: list(map(short, q["gold"].split(","))) if q["gold"] != "-" else [] for q in questions}
    assert len(gold) == 114 and sum(map(len, gold.values())) == 144
    results = defaultdict(dict)
    similarity = []
    # 两种向量共用带前缀索引的关键词排名，排除跨索引 BM25 同分排序的影响。
    bm = {}
    for variant, label in (("prefix", "双端前缀"), ("plain", "无前缀")):
        raw = archive.read(BASE + RUN + variant + "/test.jsonl").splitlines()
        for q, line in zip(questions, raw, strict=True):
            record = json.loads(line)
            key = q["id"]
            assert record["id"] == key
            hits = record["report"]["candidates"]
            if variant == "prefix":
                bm[key] = [short(c) for r, c in sorted((h["bm25Rank"], h["chunkId"]) for h in hits if h["bm25Rank"])]
                results["快照回放", "原问题", "-", "BM25"][key] = bm[key][:5]
            vector = sorted((h["vectorRank"], short(h["chunkId"]), h["cosineSimilarity"])
                            for h in hits if h["vectorRank"])
            assert [v[0] for v in vector] == list(range(1, 21))
            for r, chunk, cosine in vector:
                similarity.append((label, key, q["type"], r, chunk, cosine, int(chunk in gold[key])))
            for cutoff in ([-1, .15, .20, .25, .30, .55] if variant == "prefix" else [-1, .20, .55]):
                vec = [c for r, c, s in vector if s >= cutoff]
                for method, top in [("Vector", vec[:5]), ("Shared", fuse(bm[key], vec, 2)), ("Dual", fuse(bm[key], vec, 3))]:
                    results["快照回放", label, cutoff, method][key] = top
    # 新索引只读已保存的 Top5，逐题核对三项指标。
    for row in read_table(archive, "runs/20261213-defaults/es_cases.tsv"):
        if row["split"] != "test":
            continue
        key = row["id"]
        top = row["top5"].split(",") if row["top5"] else []
        if gold[key]:
            observed = metrics(gold[key], top)[3:]
            assert all(math.isclose(x, float(row[col])) for x, col in zip(observed, ("recall5", "mrr5", "ndcg5")))
        if row["method"] == "BM25":
            results["新索引复测", "原问题", "-", "BM25"][key] = top
        else:
            results["新索引复测", "双端前缀", .20, row["method"]][key] = top

    totals, cases = [], []
    for spec, ranks in results.items():
        assert ranks.keys() == gold.keys()
        groups = defaultdict(list)
        negatives = 0
        for q in questions:
            key = q["id"]
            top = ranks[key]
            if gold[key]:
                values = metrics(gold[key], top)
                groups["全部"].append(values)
                groups[q["type"]].append(values)
            else:
                values = [""] * 6
                negatives += bool(top)
            cases.append((*spec, key, q["type"], q["query"], ",".join(gold[key]), ",".join(top), *values))
        for group, values in groups.items():
            cols = list(zip(*values))
            totals.append((*spec, group, len(values), *map(sum, cols[:3]), *map(mean, cols),
                           negatives if group == "全部" else ""))
    fields = "来源 输入 余弦门槛 方法 "
    write_table("指标汇总.tsv", fields + "题型 题数 首条命中题数 前五命中题数 前五找全题数 Hit@1 Hit@5 Complete@5 Recall@5 MRR@5 nDCG@5 无答案非空题数", totals)
    write_table("逐题证据.tsv", fields + "题号 题型 问题 标注分块 前五分块 Hit@1 Hit@5 Complete@5 Recall@5 MRR@5 nDCG@5", cases)
    write_table("向量候选.tsv", "输入 题号 题型 向量名次 分块 余弦相似度 命中标注", similarity)
    chunks = json.loads(archive.read(BASE + RUN + "prefix/chunks.json"))
    write_table("分块索引.tsv", "分块 文档名 标题路径 正文", [(short(c["chunkId"]), c["documentTitle"],
                c["headingPath"], c["content"].replace("\n", "\\n")) for c in chunks])
    print(f"已复核 {len(results)} 组结果，{len(cases)} 条逐题记录，{len(similarity)} 条向量候选。")


if __name__ == "__main__":
    with ZipFile(ROOT / "实验快照.zip") as archive:
        for line in archive.read("SHA256SUMS.txt").decode().splitlines():
            digest, name = line.split("  ", 1)
            assert hashlib.sha256(archive.read(name)).hexdigest() == digest, name
        check_grid(archive)
        replay(archive)
