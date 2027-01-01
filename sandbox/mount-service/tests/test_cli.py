import json
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import MagicMock

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from cli import run_cli
from state import MountStateStore


class CliTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        root = Path(self.tmp.name)
        self.state_dir = root / "state"
        self.mounts_dir = root / "mounts"
        self.store = MountStateStore(self.state_dir, self.mounts_dir)
        rec, _ = self.store.acquire("11111111-1111-1111-1111-111111111111", "chat_01", "run-1")
        self.store.mark_recovery_required("run-1", "writeback failed")
        Path(rec.cache_dir).mkdir(parents=True, exist_ok=True)

    def test_inspect_and_unlock(self):
        code, out = run_cli(["--state-dir", str(self.state_dir), "--mount-base-dir", str(self.mounts_dir), "inspect"])
        self.assertEqual(0, code)
        records = json.loads(out)
        self.assertEqual(1, len(records))
        self.assertEqual("RECOVERY_REQUIRED", records[0]["status"])

        code, _ = run_cli([
            "--state-dir", str(self.state_dir),
            "--mount-base-dir", str(self.mounts_dir),
            "unlock", "--run-id", "run-1",
        ])
        self.assertEqual(0, code)
        reloaded = MountStateStore(self.state_dir, self.mounts_dir)
        self.assertEqual(("FREE", None), reloaded.session_status("11111111-1111-1111-1111-111111111111", "chat_01"))

    def test_flush_reauthorizes_and_releases_lock(self):
        creds_file = Path(self.tmp.name) / "creds.json"
        creds_file.write_text(json.dumps({
            "accessKeyId": "AKIA",
            "secretAccessKey": "SECRET",
            "sessionToken": "TOKEN",
        }), encoding="utf-8")
        manager = MagicMock()
        manager.mount.return_value = (999, 18080)
        code, _ = run_cli(
            [
                "--state-dir", str(self.state_dir),
                "--mount-base-dir", str(self.mounts_dir),
                "flush", "--run-id", "run-1", "--credentials-file", str(creds_file),
            ],
            manager_factory=lambda: manager,
        )
        self.assertEqual(0, code)
        manager.mount.assert_called_once()
        manager.unmount.assert_called_once()
        reloaded = MountStateStore(self.state_dir, self.mounts_dir)
        self.assertEqual(("FREE", None), reloaded.session_status("11111111-1111-1111-1111-111111111111", "chat_01"))
