import io
import tempfile
import unittest
from pathlib import Path
from unittest.mock import MagicMock

import sys
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from workspace_sync import pull, push


class FakeS3:
    def __init__(self):
        self.objects = {}

    def list_objects_v2(self, Bucket, Prefix, ContinuationToken=None):
        contents = [{"Key": k} for k in sorted(self.objects) if k.startswith(Prefix)]
        return {"Contents": contents, "IsTruncated": False}

    def download_fileobj(self, bucket, key, fileobj):
        fileobj.write(self.objects[key])

    def upload_fileobj(self, fileobj, bucket, key):
        self.objects[key] = fileobj.read()

    def delete_objects(self, Bucket, Delete):
        for item in Delete["Objects"]:
            self.objects.pop(item["Key"], None)
        return {}


class WorkspaceSyncTest(unittest.TestCase):
    def test_pull_and_push_syncs_nested_files_and_deletions(self):
        s3 = FakeS3()
        prefix = "u1/s1/workspaces/"
        s3.objects[prefix + "report.csv"] = b"a,1\n"
        s3.objects[prefix + "sub/old.txt"] = b"remove me"
        s3.objects["u2/s1/workspaces/other.txt"] = b"keep"

        with tempfile.TemporaryDirectory() as tmp:
            ws = Path(tmp) / "workspace"
            pull(s3, "data-agent-exports", prefix, ws)
            self.assertEqual(b"a,1\n", (ws / "report.csv").read_bytes())
            self.assertEqual(b"remove me", (ws / "sub/old.txt").read_bytes())

            (ws / "report.csv").write_bytes(b"a,2\n")
            (ws / "sub/old.txt").unlink()
            (ws / "new.txt").write_bytes(b"hello")

            push(s3, "data-agent-exports", prefix, ws)

        self.assertEqual(b"a,2\n", s3.objects[prefix + "report.csv"])
        self.assertEqual(b"hello", s3.objects[prefix + "new.txt"])
        self.assertNotIn(prefix + "sub/old.txt", s3.objects)
        self.assertEqual(b"keep", s3.objects["u2/s1/workspaces/other.txt"])

    def test_pull_empty_prefix_creates_workspace_dir(self):
        s3 = FakeS3()
        with tempfile.TemporaryDirectory() as tmp:
            ws = Path(tmp) / "workspace"
            pull(s3, "data-agent-exports", "u1/empty/workspaces/", ws)
            self.assertTrue(ws.is_dir())
            self.assertEqual([], list(ws.iterdir()))
