import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import MagicMock, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from rclone_manager import RcloneConfig, RcloneManager, WritebackError
from state import StateRecord


class RcloneManagerTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        self.config = RcloneConfig(
            endpoint="http://minio:9000",
            region="us-east-1",
            bucket="data-agent-exports",
            path_style=True,
        )
        self.record = StateRecord(
            run_id="run-1",
            user_id="11111111-1111-1111-1111-111111111111",
            session_id="chat_01",
            mount_point=str(self.root / "mnt"),
            cache_dir=str(self.root / "cache"),
            config_file=str(self.root / "rclone.conf"),
            status="MOUNTING",
            rc_port=0,
            pid=0,
        )
        self.creds = {
            "accessKeyId": "AKIA-TEST",
            "secretAccessKey": "SECRET-TEST",
            "sessionToken": "TOKEN-TEST",
        }

    def test_mount_uses_scoped_prefix_vfs_writes_and_uid_10001(self):
        proc = MagicMock()
        proc.pid = 4321
        proc.poll.return_value = None
        mgr = RcloneManager(
            self.config,
            popen=MagicMock(return_value=proc),
            rc_call=MagicMock(return_value={}),
            mount_verifier=MagicMock(return_value=True),
            unmount_cmd=MagicMock(),
        )
        pid, rc_port = mgr.mount(self.record, self.creds)
        self.assertEqual(4321, pid)
        self.assertGreater(rc_port, 0)
        cmd = mgr.popen.call_args[0][0]
        self.assertIn("mount", cmd)
        self.assertIn(
            "remote:data-agent-exports/11111111-1111-1111-1111-111111111111/chat_01/workspaces",
            cmd,
        )
        self.assertIn("--vfs-cache-mode", cmd)
        self.assertIn("writes", cmd)
        self.assertIn("--cache-dir", cmd)
        self.assertIn(self.record.cache_dir, cmd)
        self.assertIn("--uid", cmd)
        self.assertIn("10001", cmd)
        self.assertIn("--gid", cmd)
        self.assertIn("--allow-other", cmd)
        self.assertIn("--s3-no-check-bucket", cmd)
        self.assertNotIn("--rc-no-auth", cmd)
        popen_kwargs = mgr.popen.call_args[1]
        self.assertIn("RCLONE_RC_USER", popen_kwargs["env"])
        self.assertIn("RCLONE_RC_PASS", popen_kwargs["env"])
        self.assertNotEqual(-1, popen_kwargs["stderr"])
        conf_text = Path(self.record.config_file).read_text(encoding="utf-8")
        self.assertIn("session_token = TOKEN-TEST", conf_text)
        self.assertIn("force_path_style = true", conf_text)

    def test_mount_verifies_empty_prefix_and_cleans_up_on_probe_failure(self):
        proc = MagicMock()
        proc.pid = 4321
        proc.poll.return_value = None
        mgr = RcloneManager(
            self.config,
            popen=MagicMock(return_value=proc),
            rc_call=MagicMock(return_value={}),
            mount_verifier=MagicMock(side_effect=RuntimeError("not writable")),
            unmount_cmd=MagicMock(),
        )
        with self.assertRaises(RuntimeError):
            mgr.mount(self.record, self.creds)
        proc.terminate.assert_called_once()
        proc.wait.assert_called()
        self.assertFalse(Path(self.record.config_file).exists())

    def test_unmount_waits_for_delayed_vfs_writeback(self):
        self.record.status = "MOUNTED"
        self.record.rc_port = 18080
        Path(self.record.cache_dir).mkdir(parents=True, exist_ok=True)
        (Path(self.record.cache_dir) / "pending.tmp").write_text("x", encoding="utf-8")
        Path(self.record.config_file).write_text("[remote]\n", encoding="utf-8")

        responses = [
            {"diskCache": {"uploadsInProgress": 1, "uploadsQueued": 1, "erroredFiles": 0, "outOfSpace": False}},
            {"diskCache": {"uploadsInProgress": 0, "uploadsQueued": 0, "erroredFiles": 0, "outOfSpace": False}},
            {"errors": 0, "fatalError": False, "lastError": ""},
        ]
        rc_call = MagicMock(side_effect=responses)
        unmount_cmd = MagicMock()
        mgr = RcloneManager(
            self.config,
            rc_call=rc_call,
            unmount_cmd=unmount_cmd,
            sleep_fn=lambda _: None,
        )
        mgr.unmount(self.record, flush_timeout_seconds=10)
        self.assertEqual(3, rc_call.call_count)
        unmount_cmd.assert_called_once_with(self.record.mount_point)
        self.assertFalse(Path(self.record.cache_dir).exists())
        self.assertFalse(Path(self.record.config_file).exists())

    def test_unmount_preserves_cache_on_vfs_errored_files_or_core_stats_errors(self):
        self.record.status = "MOUNTED"
        self.record.rc_port = 18080
        Path(self.record.cache_dir).mkdir(parents=True, exist_ok=True)
        cached = Path(self.record.cache_dir) / "dirty.csv"
        cached.write_text("important", encoding="utf-8")

        rc_call = MagicMock(return_value={"diskCache": {"uploadsInProgress": 0, "uploadsQueued": 0, "erroredFiles": 1}})
        unmount_cmd = MagicMock()
        mgr = RcloneManager(
            self.config,
            rc_call=rc_call,
            unmount_cmd=unmount_cmd,
            sleep_fn=lambda _: None,
        )
        with self.assertRaises(WritebackError):
            mgr.unmount(self.record, flush_timeout_seconds=5)
        unmount_cmd.assert_not_called()
        self.assertTrue(cached.exists())

        rc_call.side_effect = [
            {"diskCache": {"uploadsInProgress": 0, "uploadsQueued": 0, "erroredFiles": 0}},
            {"errors": 1, "fatalError": False, "lastError": "403 Forbidden"},
        ]
        with self.assertRaises(WritebackError):
            mgr.unmount(self.record, flush_timeout_seconds=5)
        unmount_cmd.assert_not_called()
        self.assertTrue(cached.exists())
