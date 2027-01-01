import contextlib
import json
import os
import threading
from dataclasses import asdict, dataclass
from pathlib import Path
from typing import Dict, Iterator, List, Optional, Tuple

try:
    import fcntl
except ImportError:
    fcntl = None


class SessionConflictError(RuntimeError):
    pass


class MountNotFoundError(KeyError):
    pass


@dataclass
class StateRecord:
    run_id: str
    user_id: str
    session_id: str
    mount_point: str
    cache_dir: str
    config_file: str
    status: str
    rc_port: int = 0
    pid: int = 0
    error: str = ""
    rc_user: str = ""
    rc_pass: str = ""


class MountStateStore:
    def __init__(self, state_dir: Path, base_dir: Path, reconcile_on_load: bool = True) -> None:
        self._state_dir = Path(state_dir)
        self._base_dir = Path(base_dir)
        self._state_dir.mkdir(parents=True, exist_ok=True, mode=0o700)
        self._base_dir.mkdir(parents=True, exist_ok=True, mode=0o700)
        self._lock_file = self._state_dir / ".state.lock"
        self._lock = threading.Lock()
        self._records: Dict[str, StateRecord] = {}
        self._load(reconcile_on_load=reconcile_on_load)

    @contextlib.contextmanager
    def _locked(self) -> Iterator[None]:
        with self._lock:
            if fcntl is None:
                yield
                return
            fd = os.open(self._lock_file, os.O_CREAT | os.O_RDWR, 0o600)
            try:
                fcntl.flock(fd, fcntl.LOCK_EX)
                try:
                    yield
                finally:
                    fcntl.flock(fd, fcntl.LOCK_UN)
            finally:
                os.close(fd)

    def _record_path(self, run_id: str) -> Path:
        return self._state_dir / f"{run_id}.json"

    def _persist(self, record: StateRecord) -> None:
        target = self._record_path(record.run_id)
        tmp = target.with_suffix(".json.tmp")
        data = json.dumps(asdict(record), ensure_ascii=False, indent=2).encode("utf-8")
        fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        try:
            os.write(fd, data)
            os.fsync(fd)
        finally:
            os.close(fd)
        os.replace(tmp, target)

    def _load(self, reconcile_on_load: bool) -> None:
        with self._locked():
            for path in sorted(self._state_dir.glob("*.json")):
                data = json.loads(path.read_text(encoding="utf-8"))
                record = StateRecord(**data)
                if reconcile_on_load and record.status != "RECOVERY_REQUIRED":
                    record.status = "RECOVERY_REQUIRED"
                    record.error = "mount-service restarted with unclosed mount"
                    self._persist(record)
                self._records[record.run_id] = record

    def _find_by_session(self, user_id: str, session_id: str) -> Optional[StateRecord]:
        for record in self._records.values():
            if record.user_id == user_id and record.session_id == session_id:
                return record
        return None

    def acquire(self, user_id: str, session_id: str, run_id: str) -> Tuple[StateRecord, bool]:
        with self._locked():
            existing = self._records.get(run_id)
            if existing is not None:
                if existing.user_id != user_id or existing.session_id != session_id:
                    raise SessionConflictError("runId belongs to another session")
                return existing, True
            holder = self._find_by_session(user_id, session_id)
            if holder is not None:
                raise SessionConflictError(
                    f"session {user_id}/{session_id} is locked by {holder.run_id} ({holder.status})"
                )
            run_root = self._base_dir / run_id
            record = StateRecord(
                run_id=run_id,
                user_id=user_id,
                session_id=session_id,
                mount_point=str(run_root / "mnt"),
                cache_dir=str(run_root / "cache"),
                config_file=str(run_root / "rclone.conf"),
                status="MOUNTING",
            )
            self._records[run_id] = record
            self._persist(record)
            return record, False

    def mark_mounted(self, run_id: str, pid: int, rc_port: int, rc_user: str = "", rc_pass: str = "") -> StateRecord:
        with self._locked():
            record = self._require(run_id)
            record.pid = pid
            record.rc_port = rc_port
            record.rc_user = rc_user
            record.rc_pass = rc_pass
            record.status = "MOUNTED"
            record.error = ""
            self._persist(record)
            return record

    def mark_flushing(self, run_id: str) -> StateRecord:
        with self._locked():
            record = self._require(run_id)
            if record.status != "MOUNTED":
                raise SessionConflictError(f"run {run_id} cannot unmount from state {record.status}")
            record.status = "FLUSHING"
            self._persist(record)
            return record

    def mark_recovery_required(self, run_id: str, error: str) -> StateRecord:
        with self._locked():
            record = self._require(run_id)
            record.status = "RECOVERY_REQUIRED"
            record.error = error
            self._persist(record)
            return record

    def release(self, run_id: str) -> StateRecord:
        with self._locked():
            record = self._records.pop(run_id, None)
            if record is None:
                raise MountNotFoundError(run_id)
            path = self._record_path(run_id)
            if path.exists():
                path.unlink()
            return record

    def get(self, run_id: str) -> StateRecord:
        with self._locked():
            return self._require(run_id)

    def list_all(self) -> List[StateRecord]:
        with self._locked():
            return list(self._records.values())

    def session_status(self, user_id: str, session_id: str) -> Tuple[str, Optional[str]]:
        with self._locked():
            holder = self._find_by_session(user_id, session_id)
            if holder is None:
                return "FREE", None
            if holder.status == "RECOVERY_REQUIRED":
                return "RECOVERY_REQUIRED", holder.run_id
            return "ACTIVE", holder.run_id

    def _require(self, run_id: str) -> StateRecord:
        record = self._records.get(run_id)
        if record is None:
            raise MountNotFoundError(run_id)
        return record
