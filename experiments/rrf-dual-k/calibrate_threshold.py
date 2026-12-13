"""Calibrate the cosine cutoff for the selected shared k on the 20261213-02 development split."""
from pathlib import Path
from statistics import mean

from evaluate import fuse, hashes, lock, metrics, read_json, table
from followup import load

RUN = Path("runs/20261213-02")
OUT = Path("runs/20261213-defaults")
HEADER = "cutoff kb kv n recall5 mrr5 ndcg5 vector_recall5 mean_vec_count vector_negative_hits hybrid_negative_hits"


def evaluate(queries, threshold, kb, kv):
    scores, sizes = [], []
    vec_negative = hybrid_negative = 0
    for q in queries:
        vec = [c for c in q["vec"] if q["cos"][c] >= threshold]
        top = fuse(q["bm"], vec, kb, kv)
        if q["gold"]:
            sizes.append(len(vec))
            scores.append((*metrics(q["gold"], top), metrics(q["gold"], vec)[0]))
        else:
            vec_negative += bool(vec)
            hybrid_negative += bool(top)
    return (threshold, kb, kv, len(scores), *map(mean, zip(*scores)), mean(sizes), vec_negative, hybrid_negative)


def with_scores(split):
    import json
    queries = load(RUN, split, "prefix")
    with (RUN / "prefix" / f"{split}.jsonl").open(encoding="utf-8") as raw:
        for q, line in zip(queries, raw, strict=True):
            q["cos"] = {hit["chunkId"]: hit["cosineSimilarity"]
                        for hit in json.loads(line)["report"]["candidates"] if hit["vectorRank"]}
    return queries


if __name__ == "__main__":
    OUT.mkdir(exist_ok=True)
    chosen = read_json(RUN / "selection.json")
    dev = with_scores("dev")
    grid = [evaluate(dev, t, *chosen["shared"]) for t in [-1, *(i / 100 for i in range(0, 56, 5))]]
    table(OUT / "threshold_dev.tsv", HEADER, grid)
    # Among cutoffs with maximum hybrid Recall@5, take the highest to admit fewer weak matches.
    threshold = max(grid, key=lambda row: (row[4], row[0]))[0]
    lock(OUT / "calibration.json", {"shared": chosen["shared"], "threshold": threshold,
         "inputs": hashes([RUN / "selection.json", RUN / "prefix/dev.jsonl", Path("data/dev.tsv")])})
    test = with_scores("test")
    rows = [evaluate(test, t, *args) for t in (-1, threshold)
            for args in (chosen["shared"], chosen["dual"], (3, 3), (60, 60))]
    table(OUT / "threshold_test.tsv", HEADER, rows)
    print((OUT / "threshold_test.tsv").read_text(encoding="utf-8"))
