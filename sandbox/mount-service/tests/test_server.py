import json
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import MagicMock

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from rclone_manager import WritebackError
from server import MountServiceApp
from state import MountStateStore


class MountServiceAppTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        root = Path(self.tmp.name)
        self.store = MountStateStore(root / "state", root / "mounts")
        self.manager = MagicMock()
        self.manager.mount.return_value = (1234, 18080)
        self.app = MountServiceApp(self.store, self.manager, flush_timeout_seconds=30)
        self.uid = "11111111-1111-1111-1111-111111111111"
        self.creds = {
            "accessKeyId": "AKIA",
            "secretAccessKey": "SECRET",
            "sessionToken": "TOKEN",
        }

    def test_mount_idempotent_conflict_and_validation(self):
        status, body = self.app.handle_mount({
            "userId": self.uid,
            "sessionId": "../escape",
            "runId": "22222222-2222-2222-2222-222222222222",
            "credentials": self.creds,
        })
        self.assertEqual(400, status)

        status, body = self.app.handle_mount({
            "userId": self.uid,
            "sessionId": "chat_01",
            "runId": "22222222-2222-2222-2222-222222222222",
            "credentials": self.creds,
        })
        self.assertEqual(200, status)
        self.assertEqual("22222222-2222-2222-2222-222222222222", body["runId"])
        self.assertTrue(body["hostPath"])

        # Idempotent retry with same runId
        status2, body2 = self.app.handle_mount({
            "userId": self.uid,
            "sessionId": "chat_01",
            "runId": "22222222-2222-2222-2222-222222222222",
            "credentials": self.creds,
        })
        self.assertEqual(200, status2)
        self.assertEqual(body["hostPath"], body2["hostPath"])
        self.assertEqual(1, self.manager.mount.call_count)

        # Conflict with different runId on same session
        status3, _ = self.app.handle_mount({
            "userId": self.uid,
            "sessionId": "chat_01",
            "runId": "33333333-3333-3333-3333-333333333333",
            "credentials": self.creds,
        })
        self.assertEqual(409, status3)

    def test_unmount_failure_marks_recovery_required_and_blocks_session(self):
        run_id = "22222222-2222-2222-2222-222222222222"
        self.app.handle_mount({
            "userId": self.uid,
            "sessionId": "chat_01",
            "runId": run_id,
            "credentials": self.creds,
        })
        self.manager.unmount.side_effect = WritebackError("vfs upload error")
        status, _ = self.app.handle_unmount(run_id)
        self.assertEqual(500, status)

        st_code, st_body = self.app.handle_session_status(self.uid, "chat_01")
        self.assertEqual(200, st_code)
        self.assertEqual("RECOVERY_REQUIRED", st_body["state"])
        self.assertEqual(run_id, st_body["runId"])

        # Repeated unmount on RECOVERY_REQUIRED must return 409 and keep RECOVERY_REQUIRED
        retry_code, _ = self.app.handle_unmount(run_id)
        self.assertEqual(409, retry_code)
        _, st_after = self.app.handle_session_status(self.uid, "chat_01")
        self.assertEqual("RECOVERY_REQUIRED", st_after["state"])

    def test_rejects_trailing_newline_in_session_id_and_credentials(self):
        status, _ = self.app.handle_mount({
            "userId": self.uid,
            "sessionId": "chat_01\n",
            "runId": "22222222-2222-2222-2222-222222222222",
            "credentials": self.creds,
        })
        self.assertEqual(400, status)

        bad_creds = dict(self.creds, secretAccessKey="sec\n[evil]\ntype = local")
        status2, _ = self.app.handle_mount({
            "userId": self.uid,
            "sessionId": "chat_01",
            "runId": "22222222-2222-2222-2222-222222222222",
            "credentials": bad_creds,
        })
        self.assertEqual(400, status2)

