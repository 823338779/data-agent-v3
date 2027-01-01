import json
import os
import shutil
import socket
import subprocess
import time
import urllib.request
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Callable, Dict, Optional, Tuple

from state import StateRecord


class WritebackError(RuntimeError):
    pass


class WritebackTimeoutError(WritebackError):
    pass


@dataclass
class RcloneConfig:
    endpoint: str
    region: str
    bucket: str
    path_style: bool = True
    rclone_bin: str = "rclone"


def _pick_loopback_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        sock.bind(("127.0.0.1", 0))
        return int(sock.getsockname()[1])


def _default_rc_call(rc_port: int, command: str) -> Dict[str, Any]:
    req = urllib.request.Request(
        f"http://127.0.0.1:{rc_port}/{command}",
        data=b"{}",
        headers={"Content-Type": "application/json"},
        method="POST",
    )
    with urllib.request.urlopen(req, timeout=5) as resp:
        return json.loads(resp.read().decode("utf-8"))


def _default_mount_verifier(mount_point: str, rc_port: int, rc_call: Callable[[int, str], Dict[str, Any]]) -> bool:
    deadline = time.monotonic() + 15.0
    path = Path(mount_point)
    while time.monotonic() < deadline:
        try:
            rc_call(rc_port, "core/pid")
            os.listdir(path)
            probe = path / ".sandbox-mount-probe"
            probe.write_bytes(b"ok")
            probe.unlink()
            return True
        except OSError:
            time.sleep(0.2)
    raise RuntimeError(f"mount point {mount_point} failed readiness probe")


def _default_unmount(mount_point: str) -> None:
    tool = shutil.which("fusermount3") or shutil.which("fusermount")
    cmd = [tool, "-u", mount_point] if tool else ["umount", mount_point]
    result = subprocess.run(cmd, capture_output=True, text=True, timeout=15)
    if result.returncode != 0:
        raise WritebackError(f"unmount failed for {mount_point}: {result.stderr.strip()}")


class RcloneManager:
    def __init__(
        self,
        config: RcloneConfig,
        popen: Optional[Callable[..., Any]] = None,
        rc_call: Optional[Callable[[int, str], Dict[str, Any]]] = None,
        mount_verifier: Optional[Callable[[str, int, Callable[[int, str], Dict[str, Any]]], bool]] = None,
        unmount_cmd: Optional[Callable[[str], None]] = None,
        sleep_fn: Callable[[float], None] = time.sleep,
    ) -> None:
        self.config = config
        self.popen = popen or subprocess.Popen
        self.rc_call = rc_call or _default_rc_call
        self.mount_verifier = mount_verifier or _default_mount_verifier
        self.unmount_cmd = unmount_cmd or _default_unmount
        self.sleep_fn = sleep_fn
        self._processes: Dict[str, Any] = {}

    def _write_config(self, config_path: Path, credentials: Dict[str, str]) -> None:
        config_path.parent.mkdir(parents=True, exist_ok=True)
        lines = [
            "[remote]",
            "type = s3",
            "provider = Minio",
            f"endpoint = {self.config.endpoint}",
            f"region = {self.config.region}",
            f"force_path_style = {'true' if self.config.path_style else 'false'}",
            f"access_key_id = {credentials['accessKeyId']}",
            f"secret_access_key = {credentials['secretAccessKey']}",
        ]
        token = credentials.get("sessionToken")
        if token:
            lines.append(f"session_token = {token}")
        config_path.write_text("\n".join(lines) + "\n", encoding="utf-8")
        try:
            os.chmod(config_path, 0o600)
        except OSError:
            pass

    def mount(self, record: StateRecord, credentials: Dict[str, str]) -> Tuple[int, int]:
        mount_path = Path(record.mount_point)
        cache_path = Path(record.cache_dir)
        config_path = Path(record.config_file)
        mount_path.mkdir(parents=True, exist_ok=True)
        cache_path.mkdir(parents=True, exist_ok=True)
        self._write_config(config_path, credentials)

        rc_port = _pick_loopback_port()
        remote_target = f"remote:{self.config.bucket}/{record.user_id}/{record.session_id}/workspaces"
        cmd = [
            self.config.rclone_bin,
            "mount",
            remote_target,
            str(mount_path),
            "--config",
            str(config_path),
            "--vfs-cache-mode",
            "writes",
            "--cache-dir",
            str(cache_path),
            "--uid",
            "10001",
            "--gid",
            "10001",
            "--allow-other",
            "--s3-no-check-bucket",
            "--rc",
            "--rc-addr",
            f"127.0.0.1:{rc_port}",
            "--rc-no-auth",
        ]
        proc = self.popen(cmd, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE)
        try:
            self.mount_verifier(str(mount_path), rc_port, self.rc_call)
        except Exception:
            proc.terminate()
            self._remove_file(config_path)
            raise
        self._processes[record.run_id] = proc
        return int(proc.pid), rc_port

    def unmount(self, record: StateRecord, flush_timeout_seconds: int = 120) -> None:
        if record.rc_port <= 0:
            raise WritebackError("missing rclone rc port")
        deadline = time.monotonic() + float(flush_timeout_seconds)
        while True:
            proc = self._processes.get(record.run_id)
            if proc is not None and proc.poll() is not None:
                raise WritebackError(f"rclone process exited unexpectedly with code {proc.poll()}")
            try:
                stats = self.rc_call(record.rc_port, "vfs/stats")
            except Exception as exc:
                raise WritebackError(f"rclone rc unreachable: {exc}") from exc
            errors = int(stats.get("errors", 0))
            disk = stats.get("diskCache", {})
            in_progress = int(disk.get("uploadsInProgress", 0))
            queued = int(disk.get("uploadsQueued", 0))
            if errors > 0:
                raise WritebackError(f"vfs writeback reported {errors} error(s)")
            if in_progress == 0 and queued == 0:
                break
            if time.monotonic() >= deadline:
                raise WritebackTimeoutError(
                    f"vfs writeback timed out with {in_progress} in-progress and {queued} queued"
                )
            self.sleep_fn(0.2)

        self.unmount_cmd(record.mount_point)
        proc = self._processes.pop(record.run_id, None)
        if proc is not None:
            try:
                proc.wait(timeout=10)
            except Exception:
                proc.terminate()
        self._remove_file(Path(record.config_file))
        cache_path = Path(record.cache_dir)
        if cache_path.exists():
            shutil.rmtree(cache_path)
        mount_path = Path(record.mount_point)
        if mount_path.exists():
            try:
                mount_path.rmdir()
            except OSError:
                pass

    def _remove_file(self, path: Path) -> None:
        if path.exists():
            path.unlink()
