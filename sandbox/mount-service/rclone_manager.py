import base64
import json
import os
import secrets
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


def _validate_single_line(value: Any, name: str) -> str:
    if not isinstance(value, str) or not value or any(ord(c) < 32 or ord(c) == 127 for c in value):
        raise ValueError(f"invalid {name}")
    return value


def _default_rc_call(rc_port: int, command: str, rc_user: str = "", rc_pass: str = "") -> Dict[str, Any]:
    headers = {"Content-Type": "application/json"}
    if rc_user or rc_pass:
        token = base64.b64encode(f"{rc_user}:{rc_pass}".encode("utf-8")).decode("ascii")
        headers["Authorization"] = f"Basic {token}"
    req = urllib.request.Request(
        f"http://127.0.0.1:{rc_port}/{command}",
        data=b"{}",
        headers=headers,
        method="POST",
    )
    with urllib.request.urlopen(req, timeout=5) as resp:
        return json.loads(resp.read().decode("utf-8"))


def _default_mount_verifier(
    mount_point: str,
    rc_port: int,
    rc_call: Callable[..., Dict[str, Any]],
    run_id: str = "",
    skip_probe: bool = False,
) -> bool:
    deadline = time.monotonic() + 15.0
    path = Path(mount_point)
    while time.monotonic() < deadline:
        try:
            rc_call(rc_port, "core/pid")
            os.listdir(path)
            if not skip_probe:
                probe = path / f".sandbox-mount-probe-{run_id}"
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
        rc_call: Optional[Callable[..., Dict[str, Any]]] = None,
        mount_verifier: Optional[Callable[..., bool]] = None,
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
        self._rc_auth: Dict[str, Tuple[str, str]] = {}

    def _call_rc(self, record: StateRecord, command: str) -> Dict[str, Any]:
        if self.rc_call is _default_rc_call:
            user, pwd = self._rc_auth.get(record.run_id, (record.rc_user, record.rc_pass))
            return _default_rc_call(record.rc_port, command, user, pwd)
        return self.rc_call(record.rc_port, command)

    def _write_config(self, config_path: Path, credentials: Dict[str, str]) -> None:
        ak = _validate_single_line(credentials.get("accessKeyId"), "accessKeyId")
        sk = _validate_single_line(credentials.get("secretAccessKey"), "secretAccessKey")
        token = credentials.get("sessionToken")
        if token is not None and token != "":
            token = _validate_single_line(token, "sessionToken")
        config_path.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
        lines = [
            "[remote]",
            "type = s3",
            "provider = Minio",
            f"endpoint = {self.config.endpoint}",
            f"region = {self.config.region}",
            f"force_path_style = {'true' if self.config.path_style else 'false'}",
            f"access_key_id = {ak}",
            f"secret_access_key = {sk}",
        ]
        if token:
            lines.append(f"session_token = {token}")
        payload = ("\n".join(lines) + "\n").encode("utf-8")
        fd = os.open(config_path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        try:
            os.write(fd, payload)
            os.fsync(fd)
        finally:
            os.close(fd)

    def mount(self, record: StateRecord, credentials: Dict[str, str], skip_probe: bool = False) -> Tuple[int, int]:
        mount_path = Path(record.mount_point)
        cache_path = Path(record.cache_dir)
        config_path = Path(record.config_file)
        mount_path.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
        mount_path.mkdir(parents=True, exist_ok=True, mode=0o755)
        cache_path.mkdir(parents=True, exist_ok=True, mode=0o700)
        self._write_config(config_path, credentials)

        rc_port = _pick_loopback_port()
        rc_user = "rc-" + secrets.token_hex(8)
        rc_pass = secrets.token_hex(24)
        self._rc_auth[record.run_id] = (rc_user, rc_pass)
        record.rc_user = rc_user
        record.rc_pass = rc_pass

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
        ]
        env = dict(os.environ)
        env["RCLONE_RC_USER"] = rc_user
        env["RCLONE_RC_PASS"] = rc_pass
        stderr_log = mount_path.parent / "rclone.stderr.log"
        stderr_fd = os.open(stderr_log, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        try:
            proc = self.popen(cmd, stdout=subprocess.DEVNULL, stderr=stderr_fd, env=env)
        finally:
            os.close(stderr_fd)
        try:
            if self.mount_verifier is _default_mount_verifier:
                _default_mount_verifier(
                    str(mount_path),
                    rc_port,
                    lambda p, c: _default_rc_call(p, c, rc_user, rc_pass),
                    run_id=record.run_id,
                    skip_probe=skip_probe,
                )
            else:
                self.mount_verifier(str(mount_path), rc_port, self.rc_call)
        except Exception:
            proc.terminate()
            try:
                proc.wait(timeout=5)
            except Exception:
                proc.kill()
                proc.wait(timeout=5)
            self._rc_auth.pop(record.run_id, None)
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
                stats = self._call_rc(record, "vfs/stats")
            except Exception as exc:
                raise WritebackError(f"rclone rc unreachable: {exc}") from exc
            disk = stats.get("diskCache", {})
            errored_files = int(disk.get("erroredFiles", 0))
            out_of_space = bool(disk.get("outOfSpace", False))
            in_progress = int(disk.get("uploadsInProgress", 0))
            queued = int(disk.get("uploadsQueued", 0))
            if errored_files > 0 or out_of_space:
                raise WritebackError(f"vfs writeback failed: erroredFiles={errored_files}, outOfSpace={out_of_space}")
            if in_progress == 0 and queued == 0:
                break
            if time.monotonic() >= deadline:
                raise WritebackTimeoutError(
                    f"vfs writeback timed out with {in_progress} in-progress and {queued} queued"
                )
            self.sleep_fn(0.2)

        try:
            core = self._call_rc(record, "core/stats")
        except Exception as exc:
            raise WritebackError(f"rclone rc core/stats unreachable: {exc}") from exc
        if int(core.get("errors", 0)) > 0 or bool(core.get("fatalError", False)) or bool(core.get("lastError")):
            raise WritebackError(f"rclone core reported writeback errors: {core.get('lastError', '')}")

        self.unmount_cmd(record.mount_point)
        proc = self._processes.pop(record.run_id, None)
        self._rc_auth.pop(record.run_id, None)
        if proc is not None:
            try:
                proc.wait(timeout=10)
            except Exception:
                proc.terminate()
                proc.wait(timeout=5)
        self._remove_file(Path(record.config_file))
        cache_path = Path(record.cache_dir)
        if cache_path.exists():
            shutil.rmtree(cache_path)
        mount_path = Path(record.mount_point)
        if mount_path.exists():
            mount_path.rmdir()

    def _remove_file(self, path: Path) -> None:
        if path.exists():
            path.unlink()
