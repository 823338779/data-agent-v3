"""Read-only retrieval check on the local synthetic index after the migration rehearsal."""
import json
from collections import defaultdict
from urllib.request import Request, urlopen

from calibrate_threshold import OUT, RUN
from evaluate import fuse, labels, mean, metrics, read_json, table
from followup import load

INDEX = "agent_rrf_dualk_20261213-03_role"
FILTERS = [{"term": {"user_id": "00000000-0000-0001-0000-000000000001"}},
           {"terms": {"knowledge_base_id": ["00000000-0000-0002-0000-000000000002"]}}]


def search(index, **query):
    body = json.dumps({"_source": False, "size": 20, **query}).encode()
    req = Request(f"http://127.0.0.1:9200/{index}/_search", body, {"Content-Type": "application/json"})
    with urlopen(req) as response:
        return [h["_id"] for h in json.load(response)["hits"]["hits"]]


def verify():
    cutoff = read_json(OUT / "calibration.json")["threshold"]
    params = read_json(RUN / "selection.json")
    cases, totals = [], []
    for split in ("dev", "test"):
        scores, nonempty = defaultdict(list), defaultdict(int)
        for q in load(RUN, split, "prefix"):
            match = {"multi_match": {"query": q["query"], "type": "best_fields",
                                     "fields": ["document_title^2.0", "heading_path^1.5", "content^1.0"]}}
            bm = {"bool": {"filter": FILTERS, "must": [match]}}
            knn = {"field": "embedding", "query_vector": q["vector"], "k": 20, "num_candidates": 60,
                   "similarity": cutoff, "filter": FILTERS + [{"term": {"embedding_prefixed": True}}]}
            if q["id"] == "D40-1":
                legacy = read_json(RUN / "plain/settings.json")["index"]
                assert not search(legacy, knn=knn) and search(legacy, query=bm, min_score=1)
            b = search(INDEX, query=bm, min_score=1)
            v = search(INDEX, knn=knn)
            tops = {"BM25": b[:5], "Vector": v[:5], "Shared": fuse(b, v, *params["shared"]),
                    "Dual": fuse(b, v, *params["dual"])}
            for method, top in tops.items():
                if q["gold"]:
                    score = metrics(q["gold"], top)
                    scores[method].append(score)
                else:
                    score = ("", "", "")
                    nonempty[method] += bool(top)
                cases.append((split, q["id"], method, len(v), *score, labels(top)))
        for method, rows in scores.items():
            totals.append((split, method, len(rows), *mean(rows), nonempty[method]))
    table(OUT / "es_cases.tsv", "split id method n_vector recall5 mrr5 ndcg5 top5", cases)
    table(OUT / "es_metrics.tsv", "split method n recall5 mrr5 ndcg5 nonempty_negative", totals)
    print((OUT / "es_metrics.tsv").read_text(encoding="utf-8"))


if __name__ == "__main__":
    verify()
