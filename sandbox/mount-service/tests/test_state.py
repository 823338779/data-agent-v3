import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from state import MountStateStore, SessionConflictError, StateRecord


class StateStoreTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.state_dir = Path(self.tmp.name) / "state"
        self.base_dir = Path(self.tmp.name) / "mounts"
        self.store = MountStateStore(self.state_dir, self.base_dir)

    def test_acquire_and_release_session_lock(self):
        self.assertEqual(("FREE", None), self.store.session_status("u1", "s1"))
        rec, existed = self.store.acquire("u1", "s1", "r1")
        self.assertFalse(existed)
        self.assertEqual("MOUNTING", rec.status)
        self.assertEqual(("ACTIVE", "r1"), self.store.session_status("u1", "s1"))
        self.store.mark_mounted("r1", 12345, 5572)
        self.assertEqual("MOUNTED", self.store.get("r1").status)
        self.store.release("r1")
        self.assertEqual(("FREE", None), self.store.session_status("u1", "s1"))

    def test_rejects_concurrent_run_for_same_session(self):
        self.store.acquire("u1", "s1", "r1")
        with self.assertRaises(SessionConflictError):
            self.store.acquire("u1", "s1", "r2")
        # Different user with same sessionId is isolated and allowed
        rec_other, existed = self.store.acquire("u2", "s1", "r3")
        self.assertFalse(existed)
        self.assertEqual("r3", rec_other.run_id)

    def test_idempotent_mount_for_same_run_id(self):
        first, existed = self.store.acquire("u1", "s1", "r1")
        self.assertFalse(existed)
        self.store.mark_mounted("r1", 999, 5572)
        second, existed = self.store.acquire("u1", "s1", "r1")
        self.assertTrue(existed)
        self.assertEqual(first.mount_point, second.mount_point)
        self.assertEqual("MOUNTED", second.status)

    def test_startup_marks_leftover_records_recovery_required(self):
        rec, _ = self.store.acquire("u1", "s1", "r1")
        self.store.mark_mounted("r1", 999, 5572)
        restarted = MountStateStore(self.state_dir, self.base_dir)
        self.assertEqual(("RECOVERY_REQUIRED", "r1"), restarted.session_status("u1", "s1"))
        loaded = restarted.get("r1")
        self.assertEqual("RECOVERY_REQUIRED", loaded.status)
        self.assertEqual(rec.cache_dir, loaded.cache_dir)
        with self.assertRaises(SessionConflictError):
            restarted.acquire("u1", "s1", "r2")

    def test_non_reconciling_load_does_not_mutate_active_records(self):
        self.store.acquire("u1", "s1", "r1")
        self.store.mark_mounted("r1", 999, 5572)
        reader = MountStateStore(self.state_dir, self.base_dir, reconcile_on_load=False)
        self.assertEqual("MOUNTED", reader.get("r1").status)
        self.assertEqual(("ACTIVE", "r1"), reader.session_status("u1", "s1"))

    def test_mark_flushing_only_allowed_from_mounted(self):
        self.store.acquire("u1", "s1", "r1")
        with self.assertRaises(SessionConflictError):
            self.store.mark_flushing("r1")
        self.store.mark_mounted("r1", 999, 5572)
        self.store.mark_recovery_required("r1", "err")
        with self.assertRaises(SessionConflictError):
            self.store.mark_flushing("r1")
        self.assertEqual("RECOVERY_REQUIRED", self.store.get("r1").status)

