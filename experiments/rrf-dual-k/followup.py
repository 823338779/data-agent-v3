"""Independent follow-up. Uses new questions, matching documents and two ES indices."""
import json
import sys
import uuid
from collections import Counter, defaultdict
from pathlib import Path

import numpy as np

from evaluate import (DATA, INPUTS, OLD, compare, eligible, fuse, grid_search,
                      hashes, labels, lock, mean, metrics, preview_ks, read_json, read_tsv, table)

BASE = Path("runs/20261213-01")
SOURCE = [*INPUTS, Path("FOLLOWUP.md"), DATA / "followup.md", DATA / "holdout.tsv",
          BASE / "chunks.json", BASE / "E.f32", BASE / "passage.f32", Path("evaluate.py"),
          Path("../../backend/app/src/test/java/com/dataagent/app/knowledge/InputComparisonIT.java")]


def prepare(run):
    docs = (DATA / "followup.md").read_text(encoding="utf-8").split("\n# ")
    assert len(docs) == 18 and all(d.count("\n## ") == 4 for d in docs)
    seen = {q["query"].strip("？") for path in (DATA / "dev.tsv", DATA / "test.tsv", OLD / "queries.tsv")
            for q in read_tsv(path)}
    counts = Counter()
    rows = read_tsv(DATA / "holdout.tsv")
    assert len(rows) == len({r["id"] for r in rows}) == 114
    for row in rows:
        key, doc, kind, query, gold = row.values()
        assert query.strip("？") not in seen
        seen.add(query.strip("？"))
        counts[doc, kind] += 1
        if kind == "无答案":
            assert gold == doc == "-"
        else:
            i = int(doc[1:])
            assert 40 <= i <= 57
            assert set(gold.split(",")) <= {str(uuid.UUID(int=i)) + "#" + str(j) for j in range(4)}
            assert len(set(gold.split(","))) == (2 if kind == "多证据" else 1)
    assert counts.pop(("-", "无答案")) == 6 and len(counts) == 54 and set(counts.values()) == {2}
    run.mkdir(parents=True, exist_ok=True)
    lock(run / "inputs.json", hashes(SOURCE, run))


def load(run, split, variant):
    file = "dev.tsv" if split == "dev" else "holdout.tsv"
    qs = read_tsv(DATA / file)
    ids = {c["chunkId"] for c in read_json(run / variant / "chunks.json")}
    with (run / variant / (split + ".jsonl")).open(encoding="utf-8") as f:
        for q, line in zip(qs, f, strict=True):
            data = json.loads(line)
            report = data["report"]
            assert q["id"] == data["id"]
            assert (report["bm25TopK"], report["bm25MinScore"], report["vectorTopK"],
                    report["vectorMinSimilarity"], report["topK"]) == (20, 1, 20, -1, 5)
            items = report["candidates"]
            bm, vec = eligible(items, "bm25Rank"), eligible(items, "vectorRank")
            assert len(vec) == 20 and len(set(vec)) == len(vec)
            assert fuse(bm, vec, *preview_ks(report)) == [c["chunkId"] for c in items[:report["returnedCount"]]]
            gold = set(q["gold"].split(",")) if q["gold"] != "-" else set()
            assert gold <= ids
            cos = {c["chunkId"]: c["cosineSimilarity"] for c in items if c["vectorRank"]}
            q.update(bm=bm, vec=vec, gold=gold, vector=data["vector"],
                     cutoff=[c for c in vec if cos[c] >= 0.55])
    print(split, variant, len(qs), "production Top5 matched")
    return qs


def inputs(run, split, plain, prefix):
    details = []
    records = defaultdict(list)
    negatives = defaultdict(list)
    mismatches = []
    for a, b in zip(plain, prefix, strict=True):
        assert a["id"] == b["id"]
        if a["bm"] != b["bm"]:
            mismatches.append((b["id"], labels(a["bm"]), labels(b["bm"])))
        # Hold the BM25 ordering fixed across all methods, including any equal-score ties.
        bm = b["bm"]
        tops = {"BM25": bm, "raw_vec": a["cutoff"], "raw_vec_open": a["vec"],
                "prefix_vec_cut": b["cutoff"], "prefix_vec": b["vec"],
                "raw_RRF60": fuse(bm, a["cutoff"], 60, 60), "raw_dual_1_40": fuse(bm, a["cutoff"], 1, 40),
                "prefix_RRF60": b["top"]["RRF60"], "prefix_shared": b["top"]["Shared"],
                "prefix_dual": b["top"]["Dual"]}
        for name, top in tops.items():
            gold = b["gold"]
            if gold:
                scores = metrics(gold, top)
                records[name].append(scores)
            else:
                scores = ("", "", "")
                negatives[name].append(bool(top))
            details.append((b["id"], name, *scores, labels(top[:5])))
    table(run / f"{split}_bm_ties.tsv", "id plain_bm prefix_bm", mismatches)
    table(run / f"{split}_input_details.tsv", "id method recall5 mrr5 ndcg5 top5", details)
    table(run / f"{split}_inputs.tsv", "method n recall5 mrr5 ndcg5 negative_rate",
          [(name, len(rows), *mean(rows), np.mean(negatives[name])) for name, rows in records.items()])
    print("different BM25 rankings", len(mismatches))
    print((run / f"{split}_inputs.tsv").read_text(encoding="utf-8"))


def exact(run, split, variant, qs):
    path = run / variant
    dim = read_json(path / "settings.json")["dimensions"]
    ids = [c["chunkId"] for c in read_json(path / "chunks.json")]
    x = np.fromfile(path / "E.f32", dtype=">f4").astype(float).reshape(len(ids), dim)
    qv = np.array([q["vector"] for q in qs], dtype="f4").astype(float)
    sims = (qv / np.linalg.norm(qv, axis=1, keepdims=True)) @ (x / np.linalg.norm(x, axis=1, keepdims=True)).T
    detail, scores = [], []
    for q, sim in zip(qs, sims, strict=True):
        top = [ids[i] for i in np.argsort(-sim, kind="stable")[:20]]
        if q["gold"]:
            values = (*metrics(q["gold"], top), len(set(top) & set(q["vec"])) / 20)
            scores.append(values)
            detail.append((q["id"], *values, labels(top)))
    table(path / f"{split}_exact_details.tsv", "id recall5 mrr5 ndcg5 overlap20 exact_top20", detail)
    return (variant, len(scores), *mean(scores))


def run_phase(phase, run):
    if phase == "prepare":
        prepare(run)
        return
    assert phase in ("tune", "test")
    assert read_json(run / "inputs.json") == hashes(SOURCE, run)
    assert read_json(run / "plain/chunks.json") == read_json(run / "prefix/chunks.json")
    frozen = [run / "inputs.json", Path("followup.py")]
    frozen.extend(run / sub / p for sub in ("plain", "prefix")
                  for p in ("dev.jsonl", "chunks.json", "settings.json", "E.f32"))
    if phase == "test":
        params = read_json(run / "selection.json")
        assert params["frozen"] == hashes(frozen, run)
        lock(run / "holdout.json", hashes([run / "selection.json", run / "plain/test.jsonl",
                                           run / "prefix/test.jsonl"]))
    split = "dev" if phase == "tune" else "test"
    plain, prefix = (load(run, split, variant) for variant in ("plain", "prefix"))
    if phase == "tune":
        params = grid_search(run, [q for q in prefix if q["gold"]], True)
        lock(run / "selection.json", {**params, "frozen": hashes(frozen, run)})
        print("selected", params)
    compare(run / "prefix", split, prefix, params)
    inputs(run, split, plain, prefix)
    table(run / f"{split}_exact.tsv", "variant n recall5 mrr5 ndcg5 overlap20",
          [exact(run, split, "plain", plain), exact(run, split, "prefix", prefix)])


if __name__ == "__main__":
    run_phase(sys.argv[1], Path("runs") / sys.argv[2])
