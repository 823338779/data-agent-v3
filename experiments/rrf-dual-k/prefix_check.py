"""Exploratory comparison of literal text prefixes, development questions only."""
import sys
from itertools import product
from pathlib import Path

import numpy as np

from evaluate import labels, load_split, mean, metrics, read_json, table


def normalize(x):
    return x / np.linalg.norm(x, axis=1, keepdims=True)


def prefix_check(run):
    qs = load_split(run, "dev")
    ids = [x["chunkId"] for x in read_json(run / "chunks.json")]
    dim = read_json(run / "settings.json")["dimensions"]
    vectors = {k: normalize(np.fromfile(run / (k + ".f32"), dtype=">f4").astype(float).reshape(-1, dim))
               for k in ("batch", "query", "E", "passage")}
    vectors["single"] = normalize(np.array([q["vector"] for q in qs], dtype="f4").astype(float))
    summary, rows = [], []
    for query, doc in product(("single", "batch", "query"), ("E", "passage")):
        similarities = vectors[query] @ vectors[doc].T
        positive, negative, maximum = [], [], []
        for q, sim in zip(qs, similarities, strict=True):
            order = np.argsort(-sim, kind="stable")[:20]
            top = [ids[i] for i in order if sim[i] >= 0.55]
            unfiltered = [ids[i] for i in order]
            gold = q["gold"]
            if gold:
                scores = (metrics(gold, top)[0], len(gold.intersection(top)) / len(gold),
                          metrics(gold, unfiltered)[0])
                positive.append(scores)
                maximum.append(sim.max())
            else:
                negative.append(bool(top))
                scores = ("", "", "")
            rows.append((query, doc, q["id"], *scores, sim.max(), len(top), labels(unfiltered[:5])))
        summary.append((query, doc, len(positive), *mean(positive), np.median(maximum), np.mean(negative)))
    table(run / "prefix_dev.tsv", "query doc n recall5 recall20 unfiltered5 median_max negative_rate", summary)
    table(run / "prefix_details.tsv", "query doc id recall5 recall20 unfiltered5 max_cos count top5_unfiltered", rows)
    print((run / "prefix_dev.tsv").read_text(encoding="utf-8"))


if __name__ == "__main__":
    prefix_check(Path("runs") / sys.argv[1])
