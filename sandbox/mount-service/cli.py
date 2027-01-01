import argparse
import json
import os
import shutil
import sys
from dataclasses import asdict
from pathlib import Path
from typing import Callable, List, Optional, Tuple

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
    store = MountStateStore(Path(args.state_dir), Path(args.mount_base_dir))

    if args.command == "inspect":
        return 0, json.dumps([asdict(rec) for rec in store.list_all()], ensure_ascii=False, indent=2)

    if args.command == "flush":
        record = store.get(args.run_id)
        creds = json.loads(Path(args.credentials_file).read_text(encoding="utf-8"))
        manager = manager_factory()
        pid, rc_port = manager.mount(record, creds)
        record = store.mark_mounted(record.run_id, pid, rc_port)
        manager.unmount(record, flush_timeout_seconds=args.flush_timeout_seconds)
        store.release(record.run_id)
        return 0, json.dumps({"status": "FLUSHED", "runId": record.run_id})

    if args.command == "unlock":
        record = store.release(args.run_id)
        for path_str in (record.config_file,):
            path = Path(path_str)
            if path.exists():
                path.unlink()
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
