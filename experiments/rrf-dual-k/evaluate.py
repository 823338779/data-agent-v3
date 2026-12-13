"""Offline, document-split RRF experiment. Run from this directory."""
import csv
import gzip
import hashlib
import json
import math
import sys
import uuid
from collections import Counter, defaultdict
from itertools import product
from pathlib import Path

import numpy as np

DATA = Path("data")
OLD = Path("../../backend/app/src/test/resources/retrieval")
KS = (1, 2, 3, 4, 5, 7, 10, 15, 20, 30, 40, 60, 79, 100, 160, 300)
GAIN = [1 / math.log2(rank + 1) for rank in range(1, 6)]
INPUTS = [Path("PROTOCOL.md"), DATA / "documents.md", DATA / "dev.tsv", DATA / "test.tsv", OLD / "corpus.md"]


def hashes(paths, run=None):
    """Validate archived code against its original lock even after the app's document version API changes."""
    result = {}
    for p in paths:
        source = p
        if run and (run / "source").is_dir() and p.suffix in (".py", ".java"):
            source = run / "source" / p.name
        data = source.read_bytes()
        if p.suffix in (".md", ".json", ".tsv", ".jsonl", ".py", ".java"):
            data = data.replace(b"\r\n", b"\n")
        result[p.as_posix()] = hashlib.sha256(data).hexdigest()
    return result


def read_tsv(path):
    with path.open(encoding="utf-8-sig", newline="") as f:
        return list(csv.DictReader(f, delimiter="\t"))


def table(path, header, rows):
    opener = gzip.open if path.suffix == ".gz" else open
    with opener(path, "wt", encoding="utf-8", newline="") as f:
        w = csv.writer(f, delimiter="\t", lineterminator="\n")
        w.writerow(header.split())
        w.writerows(rows)


def lock(path, obj):
    if path.exists():
        assert json.loads(path.read_text(encoding="utf-8")) == obj, f"Inputs changed: {path}"
    else:
        path.write_text(json.dumps(obj, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(path, "verified")


def prepare(run):
    docs = (DATA / "documents.md").read_text(encoding="utf-8").split("\n# ")
    assert len(docs) == 38 and all(d.count("\n## ") == 4 for d in docs[:36])
    seen = {q["query"].strip("？") for q in read_tsv(OLD / "queries.tsv")}
    ids = set()
    for split, n in (("dev", 12), ("test", 24)):
        counts = Counter()
        for row in read_tsv(DATA / f"{split}.tsv"):
            key, doc, kind, query, gold = row.values()
            assert query.strip("？") not in seen and key not in ids
            ids.add(key)
            seen.add(query.strip("？"))
            counts[doc, kind] += 1
            if kind == "无答案":
                assert gold == doc == "-"
                continue
            i = int(doc[1:])
            assert 1 <= i <= 36 and (i % 3 == 1) == (split == "dev")
            chunks = {str(uuid.UUID(int=i)) + "#" + str(j) for j in range(4)}
            assert set(gold.split(",")) <= chunks
            assert len(set(gold.split(","))) == (2 if kind == "多证据" else 1)
        assert counts.pop(("-", "无答案")) == 6
        assert len(counts) == n * 3 and set(counts.values()) == {2}
        print(split, n, "documents,", sum(counts.values()), "answerable, 6 negative")
    run.mkdir(parents=True, exist_ok=True)
    lock(run / "inputs.json", hashes(INPUTS))


def eligible(items, field):
    ranked = sorted((item[field], item["chunkId"]) for item in items if item[field] is not None)
    assert [r for r, _ in ranked] == list(range(1, len(ranked) + 1))
    return [chunk for _, chunk in ranked]


def preview_ks(report):
    # Archived previews used a single constant for both ranks.
    if "rrfK" in report:
        return report["rrfK"], report["rrfK"]
    return report["bm25RrfK"], report["vectorRrfK"]


def fuse(bm, vec, kb, kv, weight=1.0):
    scores = {c: 1 / (kb + r) for r, c in enumerate(bm, 1)}
    for r, c in enumerate(vec, 1):
        scores[c] = scores.get(c, 0.0) + weight / (kv + r)
    return sorted(scores, key=scores.get, reverse=True)[:5]


def metrics(gold, top):
    hits = [i for i, chunk in enumerate(top[:5]) if chunk in gold]
    return (len(hits) / len(gold), 1 / (hits[0] + 1) if hits else 0,
            sum(GAIN[i] for i in hits) / sum(GAIN[:len(gold)]))


def choose(grid, shared=False):
    return min(((b, v) for b, v in grid if not shared or b == v),
               key=lambda p: (-grid[p][0], -grid[p][1], abs(p[0] - p[1]),
                              abs(p[0] - 60) + abs(p[1] - 60), *p))


def bootstrap(groups):
    means = np.array([np.mean(values) for values in groups.values()])
    draws = np.random.default_rng(20261213).choice(means, (10000, len(means)))
    return tuple(np.percentile(draws.mean(axis=1), [2.5, 97.5]))


def read_json(path):
    return json.loads(path.read_text(encoding="utf-8"))


def load_split(run, split):
    chunks = {x["chunkId"] for x in read_json(run / "chunks.json")}
    queries = read_tsv(DATA / f"{split}.tsv")
    raw = run / f"{split}.jsonl"
    with raw.open(encoding="utf-8") as f:
        for q, line in zip(queries, f, strict=True):
            row = json.loads(line)
            assert q["id"] == row["id"]
            report = row["report"]
            assert (report["bm25TopK"], report["bm25MinScore"], report["vectorTopK"],
                    report["vectorMinSimilarity"], report["topK"]) == (20, 1, 20, 0.55, 5)
            items = report["candidates"]
            q["bm"], q["vec"] = eligible(items, "bm25Rank"), eligible(items, "vectorRank")
            q["gold"] = set() if q["gold"] == "-" else set(q["gold"].split(","))
            q["vector"] = row["vector"]
            assert q["gold"] <= chunks and {i["chunkId"] for i in items} <= chunks
            assert len({i["chunkId"] for i in items}) == len(items)
            expected = [i["chunkId"] for i in items[:report["returnedCount"]]]
            assert fuse(q["bm"], q["vec"], *preview_ks(report)) == expected, q["id"]
    print(split, len(queries), "production Top5 matched")
    return queries


def short(c):
    if "#" not in c:
        return c
    doc, index = c.split("#")
    return f"D{uuid.UUID(doc).int:02d}#{index}"


def labels(seq):
    return ",".join(map(short, seq))


def mean(rows):
    return tuple(math.fsum(column) / len(rows) for column in zip(*rows))


def grid_search(run, queries, stability):
    pairs = list(product(KS, repeat=2))
    results = {}
    details = []
    summary = []
    for b, v in pairs:
        rows = []
        for q in queries:
            top = fuse(q["bm"], q["vec"], b, v)
            scores = metrics(q["gold"], top)
            rows.append(scores)
            details.append((b, v, q["id"], *scores, labels(top)))
        results[b, v] = rows
        summary.append((b, v, *mean(rows)))
    table(run / "grid.tsv", "kB kV recall5 mrr5 ndcg5", summary)
    table(run / "grid_details.tsv.gz", "kB kV id recall5 mrr5 ndcg5 top5", details)

    def select(excluded=None):
        grid = {}
        for pair, scores in results.items():
            r, _, n = mean([s for q, s in zip(queries, scores) if q["doc"] != excluded])
            grid[pair] = (r, n)
        return choose(grid, shared=True), choose(grid)

    shared, dual = select()
    if stability:
        folds = []
        for doc in sorted({q["doc"] for q in queries}):
            one, two = select(doc)
            held = [i for i, q in enumerate(queries) if q["doc"] == doc]
            folds.append((doc, one[0], *two, mean([results[one][i] for i in held])[0],
                          mean([results[two][i] for i in held])[0]))
        table(run / "leave_one_doc_out.tsv", "excluded shared kB kV shared_recall5 dual_recall5", folds)
    return {"shared": list(shared), "dual": list(dual)}


def compare(run, split, queries, params, diagnostics=True):
    methods = {"BM25": None, "Vector": None, "RRF60": (60, 60), "RRF3": (3, 3),
               "Dual3_79": (3, 79), "Weighted0.1": (3, 3, 0.1),
               "Shared": params["shared"], "Dual": params["dual"]}
    details = []
    totals = []
    deltas = []
    pos = [q for q in queries if q["gold"]]
    neg = [q for q in queries if not q["gold"]]
    groups = {"all": pos}
    for kind in sorted({q["type"] for q in pos}):
        groups[kind] = [q for q in pos if q["type"] == kind]
    if diagnostics:
        overlap = {s.split("|")[1] for s in Path("SENSITIVITY.md").read_text(encoding="utf-8").splitlines()
                   if s.startswith("|D")}
        groups["no_overlap_docs"] = [q for q in pos if q["doc"] not in overlap]
    for q in queries:
        q["top"] = {"BM25": q["bm"][:5], "Vector": q["vec"][:5]}
        q["scores"] = {}
        for name, args in methods.items():
            if args:
                q["top"][name] = fuse(q["bm"], q["vec"], *args)
            top = q["top"][name]
            scores = metrics(q["gold"], top) if q["gold"] else ("", "", "")
            q["scores"][name] = scores
            details.append((q["id"], q["type"], q["query"], labels(sorted(q["gold"])), name, *scores, labels(top)))
    for group, subset in groups.items():
        multi = [q for q in subset if len(q["gold"]) > 1]
        for name in methods:
            scores = [q["scores"][name] for q in subset]
            both = sum(q["scores"][name][0] == 1 for q in multi)
            identical = sum(q["top"][name] == q["top"]["BM25"] for q in subset)
            totals.append((group, name, len(scores), *mean(scores), len(multi), both,
                           both / len(multi) if multi else "", identical))
            if name == "Dual" or not diagnostics:
                continue
            docs = defaultdict(list)
            diff = []
            for q in subset:
                d = q["scores"]["Dual"][0] - q["scores"][name][0]
                docs[q["doc"]].append(d)
                diff.append(d)
            deltas.append((group, name, len(docs), sum(diff) / len(diff), *bootstrap(docs),
                           sum(d > 0 for d in diff), diff.count(0), sum(d < 0 for d in diff)))
    table(run / f"{split}_details.tsv", "id type query gold method recall5 mrr5 ndcg5 top5", details)
    table(run / f"{split}_metrics.tsv",
          "group method n recall5 mrr5 ndcg5 multi_n complete_n complete_rate identical_BM25_n", totals)
    if diagnostics:
        table(run / f"{split}_paired.tsv", "group dual_vs docs delta lo95 hi95 win tie loss", deltas)
        table(run / f"{split}_negative.tsv", "method n nonempty rate",
              [(m, len(neg), sum(bool(q["top"][m]) for q in neg),
                sum(bool(q["top"][m]) for q in neg) / len(neg)) for m in methods])
        analyze(run, split, pos)
    for row in totals[:len(methods)]:
        print(row[1], *[round(x, 5) for x in row[3:6]], "identical", row[-1])


def analyze(run, split, pos):
    coverage = []
    for depth in (1, 3, 5, 10, 20):
        counts = []
        for q in pos:
            g = q["gold"]
            b, v = g.intersection(q["bm"][:depth]), g.intersection(q["vec"][:depth])
            counts.append((len(b) / len(g), len(v) / len(g), len(b | v) / len(g),
                           len(g), len(b - v), len(v - b), len(b & v), len(g - (b | v))))
        coverage.append((depth, *mean([x[:3] for x in counts]), *map(sum, zip(*(x[3:] for x in counts)))))
    table(run / f"{split}_coverage.tsv",
          "depth bm_recall vec_recall union_recall gold_n bm_only vec_only both neither", coverage)
    cases = []
    for q in pos:
        g = sorted(q["gold"])
        def ranks(items):
            return ",".join(str(items.index(c) + 1) if c in items else "-" for c in g)
        cases.append((q["id"], q["query"], labels(g), ranks(q["bm"]), ranks(q["vec"]),
                      ranks(q["top"]["Dual"]), q["scores"]["Dual"][0] - q["scores"]["BM25"][0],
                      q["scores"]["Dual"][0] - q["scores"]["Shared"][0],
                      labels(q["top"]["BM25"]), labels(q["top"]["Vector"]), labels(q["top"]["Dual"])))
    table(run / f"{split}_cases.tsv",
          "id query gold bm_ranks vec_ranks dual_ranks delta_bm delta_shared bm_top5 vec_top5 dual_top5", cases)
    chunks = read_json(run / "chunks.json")
    hot = []
    for method in ("BM25", "Vector", "Dual"):
        counts = Counter(c for q in pos for c in q["top"][method])
        for c, n in counts.most_common():
            chunk = next(x for x in chunks if x["chunkId"] == c)
            hot.append((method, short(c), chunk["documentTitle"], chunk["headingPath"], n,
                        sum(c in q["gold"] and c in q["top"][method] for q in pos)))
    table(run / f"{split}_frequency.tsv", "method chunk title heading top5_n relevant_n", hot)


def exact(run, split, queries):
    pos = [q for q in queries if q["gold"]]
    ids = [x["chunkId"] for x in read_json(run / "chunks.json")]
    dim = read_json(run / "settings.json")["dimensions"]
    def unit(matrix):
        return matrix / np.linalg.norm(matrix, axis=1, keepdims=True)
    # Round-trip Jackson float strings to the original float32 before double-precision dot products.
    input_matrix = unit(np.asarray([q["vector"] for q in pos], dtype=np.float32).astype(float))
    summary = []
    detail = []
    for variant in ("ABCDE" if split == "dev" else "E"):
        matrix = np.fromfile(run / f"{variant}.f32", dtype=">f4").astype(float).reshape(len(ids), dim)
        similarities = input_matrix @ unit(matrix).T
        rows = []
        for q, cos in zip(pos, similarities, strict=True):
            order = np.argsort(-cos, kind="stable")[:20]
            top = [ids[i] for i in order if cos[i] >= 0.55]
            overlap = len(set(top) & set(q["vec"])) / len(top) if top else 1.0
            scores = (*metrics(q["gold"], top), len(q["gold"].intersection(top)) / len(q["gold"]), overlap)
            rows.append(scores)
            detail.append((variant, q["id"], *scores, labels(top),
                           ",".join(f"{cos[i]:.8f}" for i in order if cos[i] >= 0.55)))
        summary.append((variant, len(pos), *mean(rows)))
    table(run / f"{split}_exact.tsv", "variant n recall5 mrr5 ndcg5 recall20 overlap_with_ES_E", summary)
    table(run / f"{split}_exact_details.tsv",
          "variant id recall5 mrr5 ndcg5 recall20 overlap_with_ES_E exact_top20 cosine", detail)
    for row in summary:
        print(row)


def historic():
    run = Path("baseline")
    raw = read_json(OLD / "rankings.json")
    parts = defaultdict(list)
    for i, q in enumerate(read_tsv(OLD / "queries.tsv")):
        ranking = raw[q["query"]]
        q.update(id=f"L{i+1:02d}", doc="old", bm=ranking["bm25"], vec=ranking["vector"],
                 gold=set(q["relevant"].split(",")))
        parts[q["split"]].append(q)
    params = grid_search(run, parts["dev"], False)
    lock(run / "selection.json", {**params, "inputs": hashes([OLD / "queries.tsv", OLD / "rankings.json"])})
    print("historic", params)
    for split, queries in parts.items():
        compare(run, split, queries, params, diagnostics=False)


def run_phase(phase, run):
    if phase == "prepare":
        prepare(run)
        return
    assert read_json(run / "inputs.json") == hashes(INPUTS)
    paths = [run / name for name in ("inputs.json", "dev.jsonl", "settings.json", "chunks.json", "E.f32")]
    paths += [Path("SENSITIVITY.md"), Path("evaluate.py"),
              Path("../../backend/app/src/test/java/com/dataagent/app/knowledge/DualKCaptureIT.java")]
    if phase == "tune":
        queries = load_split(run, "dev")
        params = grid_search(run, [q for q in queries if q["gold"]], True)
        lock(run / "selection.json", {**params, "frozen": hashes(paths, run)})
        print("selected", params)
        compare(run, "dev", queries, params)
        return
    params = read_json(run / "selection.json")
    assert params["frozen"] == hashes(paths, run)
    if phase == "test":
        queries = load_split(run, "test")
        lock(run / "holdout.json", hashes([run / "selection.json", run / "test.jsonl"]))
        compare(run, "test", queries, params)
        exact(run, "test", queries)
    elif phase == "variants":
        exact(run, "dev", load_split(run, "dev"))
    else:
        raise ValueError(phase)


if __name__ == "__main__":
    if sys.argv[1] == "historic":
        historic()
    else:
        run_phase(sys.argv[1], Path("runs") / sys.argv[2])
