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
        self.run_id = "22222222-2222-2222-2222-222222222222"
        self.store = MountStateStore(self.state_dir, self.mounts_dir)
        rec, _ = self.store.acquire("11111111-1111-1111-1111-111111111111", "chat_01", self.run_id)
        self.store.mark_recovery_required(self.run_id, "writeback failed")
        Path(rec.cache_dir).mkdir(parents=True, exist_ok=True)

    def test_inspect_does_not_mutate_active_records_and_unlock_works(self):
        live_run = "33333333-3333-3333-3333-333333333333"
        self.store.acquire("11111111-1111-1111-1111-111111111111", "chat_live", live_run)
        self.store.mark_mounted(live_run, 999999, 18080)

        code, out = run_cli(["--state-dir", str(self.state_dir), "--mount-base-dir", str(self.mounts_dir), "inspect"])
        self.assertEqual(0, code)
        records = {r["run_id"]: r for r in json.loads(out)}
        self.assertEqual("RECOVERY_REQUIRED", records[self.run_id]["status"])
        self.assertEqual("MOUNTED", records[live_run]["status"])

        code, _ = run_cli([
            "--state-dir", str(self.state_dir),
            "--mount-base-dir", str(self.mounts_dir),
            "unlock", "--run-id", self.run_id,
        ])
        self.assertEqual(0, code)
        reloaded = MountStateStore(self.state_dir, self.mounts_dir, reconcile_on_load=False)
        self.assertEqual(("FREE", None), reloaded.session_status("11111111-1111-1111-1111-111111111111", "chat_01"))

    def test_flush_reauthorizes_and_releases_lock_and_rejects_bad_run_id(self):
        creds_file = Path(self.tmp.name) / "creds.json"
        creds_file.write_text(json.dumps({
            "accessKeyId": "AKIA",
            "secretAccessKey": "SECRET",
            "sessionToken": "TOKEN",
        }), encoding="utf-8")
        manager = MagicMock()
        manager.mount.return_value = (999, 18080)

        bad_code, _ = run_cli([
            "--state-dir", str(self.state_dir),
            "--mount-base-dir", str(self.mounts_dir),
            "unlock", "--run-id", "../evil",
        ])
        self.assertNotEqual(0, bad_code)

        code, _ = run_cli(
            [
                "--state-dir", str(self.state_dir),
                "--mount-base-dir", str(self.mounts_dir),
                "flush", "--run-id", self.run_id, "--credentials-file", str(creds_file),
            ],
            manager_factory=lambda: manager,
        )
        self.assertEqual(0, code)
        manager.mount.assert_called_once()
        manager.unmount.assert_called_once()
        reloaded = MountStateStore(self.state_dir, self.mounts_dir, reconcile_on_load=False)
        self.assertEqual(("FREE", None), reloaded.session_status("11111111-1111-1111-1111-111111111111", "chat_01"))
