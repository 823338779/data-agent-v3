"""Read-only check against a saved experiment index on local Elasticsearch."""
import datetime
import json
import pathlib
import sys
import urllib.request

import numpy as np

run = pathlib.Path("runs") / sys.argv[1]
settings = json.loads((run / "settings.json").read_bytes())
idx = settings['index']
assert idx.startswith('agent_rrf_dualk_')


def es(path):
    with urllib.request.urlopen("http://127.0.0.1:9200/" + path) as r:
        return json.load(r)


chunks = json.loads((run / "chunks.json").read_bytes())
x = np.fromfile(run / "E.f32", dtype=">f4").reshape(len(chunks), settings["dimensions"])
assert np.isfinite(x).all() and len(np.unique(x, axis=0)) == len(chunks)
data = es(idx + '/_search?size=500&track_total_hits=true')['hits']
hits = {item['_id']: item['_source'] for item in data['hits']}
assert len(hits) == data['total']['value'] == len(chunks)
for chunk, vec in zip(chunks, x):
    row = hits[chunk['chunkId']]
    assert row['document_title'] == chunk['documentTitle'] and row['heading_path'] == chunk['headingPath']
    assert row['content'] == chunk['content']
    np.testing.assert_array_equal(np.asarray(row['embedding'], dtype='f4'), vec)
print(datetime.datetime.now().isoformat())
print("All", len(chunks), "IDs, document titles, headings, chunk text and vectors match Elasticsearch.")
for item in es("_cat/indices/agent_rrf*?format=json"):
    print(item['index'], item['uuid'], item['docs.count'])
