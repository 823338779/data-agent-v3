import argparse
import json
import os
import shutil
import sys
import uuid
from dataclasses import asdict
from pathlib import Path
from typing import Callable, List, Tuple

from rclone_manager import RcloneConfig, RcloneManager
from state import MountStateStore


def _default_manager() -> RcloneManager:
    return RcloneManager(
        RcloneConfig(
            endpoint=os.environ["S3_ENDPOINT"],
            region=os.environ.get("S3_REGION", "us-east-1"),
            bucket=os.environ.get("S3_BUCKET", "data-agent-exports"),
            path_style=os.environ.get("S3_PATH_STYLE", "true").lower() == "true",
        )
    )


def _is_pid_alive(pid: int) -> bool:
    if pid <= 0:
        return False
    try:
        os.kill(pid, 0)
        return True
    except OSError:
        return False


def _validate_run_id(run_id: str) -> str:
    return str(uuid.UUID(run_id))


def run_cli(
    argv: List[str],
    manager_factory: Callable[[], RcloneManager] = _default_manager,
) -> Tuple[int, str]:
    parser = argparse.ArgumentParser(prog="mount-service-ctl")
    parser.add_argument("--state-dir", default=os.environ.get("STATE_DIR", "/var/lib/sandbox-mount/state"))
    parser.add_argument("--mount-base-dir", default=os.environ.get("MOUNT_BASE_DIR", "/var/lib/sandbox-mount/runs"))
    sub = parser.add_subparsers(dest="command", required=True)

    sub.add_parser("inspect")

    flush_cmd = sub.add_parser("flush")
    flush_cmd.add_argument("--run-id", required=True)
    flush_cmd.add_argument("--credentials-file", required=True)
    flush_cmd.add_argument("--flush-timeout-seconds", type=int, default=120)

    unlock_cmd = sub.add_parser("unlock")
    unlock_cmd.add_argument("--run-id", required=True)

    args = parser.parse_args(argv)
    store = MountStateStore(Path(args.state_dir), Path(args.mount_base_dir), reconcile_on_load=False)

    if args.command == "inspect":
        items = []
        for rec in store.list_all():
            item = asdict(rec)
            item.pop("rc_pass", None)
            items.append(item)
        return 0, json.dumps(items, ensure_ascii=False, indent=2)

    try:
        run_id = _validate_run_id(args.run_id)
    except ValueError:
        return 2, json.dumps({"error": f"invalid run-id: {args.run_id}"})

    if args.command == "flush":
        record = store.get(run_id)
        if record.status != "RECOVERY_REQUIRED":
            return 1, json.dumps({"error": f"run {run_id} is in state {record.status}, expected RECOVERY_REQUIRED"})
        if _is_pid_alive(record.pid):
            return 1, json.dumps({"error": f"previous rclone pid {record.pid} is still alive"})
        creds = json.loads(Path(args.credentials_file).read_text(encoding="utf-8"))
        manager = manager_factory()
        try:
            pid, rc_port = manager.mount(record, creds, skip_probe=True)
            record = store.mark_mounted(record.run_id, pid, rc_port, record.rc_user, record.rc_pass)
            manager.unmount(record, flush_timeout_seconds=args.flush_timeout_seconds)
            store.release(record.run_id)
            return 0, json.dumps({"status": "FLUSHED", "runId": record.run_id})
        except Exception as exc:
            store.mark_recovery_required(record.run_id, f"recovery flush failed: {exc}")
            return 1, json.dumps({"error": str(exc)})

    if args.command == "unlock":
        record = store.get(run_id)
        if _is_pid_alive(record.pid):
            return 1, json.dumps({"error": f"rclone pid {record.pid} is still alive; stop it before unlock"})
        store.release(run_id)
        config_path = Path(record.config_file)
        if config_path.exists():
            config_path.unlink()
        cache = Path(record.cache_dir)
        if cache.exists():
            shutil.rmtree(cache)
        return 0, json.dumps({"status": "UNLOCKED", "runId": record.run_id})

    return 1, "unknown command"


def main() -> int:
    code, out = run_cli(sys.argv[1:])
    print(out)
    return code


if __name__ == "__main__":
    sys.exit(main())
