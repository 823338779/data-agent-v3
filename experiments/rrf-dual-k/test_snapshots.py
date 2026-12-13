"""Independent checks on both archived results. No ES access."""
import csv
import gzip
import json
import math
import unittest
from collections import Counter, defaultdict
from pathlib import Path

from evaluate import hashes, read_json, read_tsv


class SnapshotTest(unittest.TestCase):
    def test_grid_and_selection(self):
        for run_id in ("20261213-01", "20261213-02"):
            run = Path("runs") / run_id
            chosen = read_json(run / "selection.json")
            for frozen in (chosen["frozen"], read_json(run / "inputs.json"), read_json(run / "holdout.json")):
                self.assertEqual(hashes(map(Path, frozen), run), frozen)
            grid = read_tsv(run / "grid.tsv")
            self.assertEqual(len(grid), 256)
            with gzip.open(run / "grid_details.tsv.gz", "rt", encoding="utf-8") as f:
                rows = list(csv.DictReader(f, delimiter="\t"))
            self.assertEqual(len(rows), 256 * 72)
            self.assertEqual(set(Counter(r["id"] for r in rows).values()), {256})
            values = defaultdict(list)
            for row in rows:
                values[row["kB"], row["kV"]].append(float(row["recall5"]))
            for cell in grid:
                self.assertEqual(sum(values[cell["kB"], cell["kV"]]) / 72, float(cell["recall5"]))
            self.assertEqual(max(float(r["recall5"]) for r in grid),
                             sum(values[tuple(map(str, chosen["dual"]))]) / 72)

    def test_query_results_from_saved_ids(self):
        for path, n in (("20261213-01", 144), ("20261213-02/prefix", 108)):
            run = Path("runs") / path
            rows = read_tsv(run / "test_details.tsv")
            self.assertEqual(len(rows), 8 * (n + 6))
            totals = defaultdict(list)
            for row in rows:
                if row["type"] == "无答案":
                    self.assertEqual(row["recall5"], "")
                    continue
                gold = set(row["gold"].split(","))
                top = row["top5"].split(",")
                recall = len(gold.intersection(top)) / len(gold)
                self.assertEqual(recall, float(row["recall5"]))
                totals[row["method"]].append(recall)
            for method in read_tsv(run / "test_metrics.tsv"):
                if method["group"] == "all":
                    self.assertEqual(len(totals[method["method"]]), n)
                    self.assertEqual(sum(totals[method["method"]]) / n, float(method["recall5"]))

    def test_production_scores(self):
        for path in ("20261213-01", "20261213-02/plain", "20261213-02/prefix"):
            for split in ("dev", "test"):
                with (Path("runs") / path / f"{split}.jsonl").open(encoding="utf-8") as f:
                    for line in f:
                        for c in json.loads(line)["report"]["candidates"]:
                            score = math.fsum(1 / (60 + r) for r in (c["bm25Rank"], c["vectorRank"]) if r)
                            self.assertAlmostEqual(score, c["rrfScore"] or 0.0, places=14)
