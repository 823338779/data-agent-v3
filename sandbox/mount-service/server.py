import json
import os
import re
import ssl
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any, Dict, Tuple

from rclone_manager import RcloneConfig, RcloneManager, WritebackError, WritebackTimeoutError
from state import MountNotFoundError, MountStateStore, SessionConflictError

SESSION_ID_RE = re.compile(r"^[a-zA-Z0-9_-]{1,100}$")


def _validate_uuid(value: Any, field: str) -> str:
    if not isinstance(value, str):
        raise ValueError(f"invalid {field}")
    return str(uuid.UUID(value))


def _validate_session_id(value: Any) -> str:
    if not isinstance(value, str) or not SESSION_ID_RE.match(value):
        raise ValueError("invalid sessionId")
    return value


class MountServiceApp:
    def __init__(self, store: MountStateStore, manager: RcloneManager, flush_timeout_seconds: int = 120) -> None:
        self.store = store
        self.manager = manager
        self.flush_timeout_seconds = flush_timeout_seconds

    def handle_mount(self, payload: Dict[str, Any]) -> Tuple[int, Dict[str, Any]]:
        try:
            user_id = _validate_uuid(payload.get("userId"), "userId")
            session_id = _validate_session_id(payload.get("sessionId"))
            run_id = _validate_uuid(payload.get("runId"), "runId")
            creds = payload.get("credentials")
            if not isinstance(creds, dict) or not creds.get("accessKeyId") or not creds.get("secretAccessKey"):
                raise ValueError("missing credentials")
        except ValueError as exc:
            return 400, {"error": str(exc)}

        try:
            record, existed = self.store.acquire(user_id, session_id, run_id)
        except SessionConflictError as exc:
            return 409, {"error": str(exc)}

        if existed:
            if record.status == "MOUNTED":
                return 200, {"runId": record.run_id, "hostPath": record.mount_point}
            return 409, {"error": f"run {run_id} is in state {record.status}"}

        try:
            pid, rc_port = self.manager.mount(record, creds)
            self.store.mark_mounted(run_id, pid, rc_port)
            return 200, {"runId": record.run_id, "hostPath": record.mount_point}
        except Exception as exc:
            self.store.release(run_id)
            return 500, {"error": f"mount failed: {exc}"}

    def handle_unmount(self, run_id: str) -> Tuple[int, Dict[str, Any]]:
        try:
            run_id = _validate_uuid(run_id, "runId")
        except ValueError as exc:
            return 400, {"error": str(exc)}

        try:
            record = self.store.mark_flushing(run_id)
        except MountNotFoundError:
            return 404, {"error": f"unknown runId {run_id}"}

        try:
            self.manager.unmount(record, flush_timeout_seconds=self.flush_timeout_seconds)
            self.store.release(run_id)
            return 200, {"status": "UNMOUNTED"}
        except WritebackTimeoutError as exc:
            self.store.mark_recovery_required(run_id, str(exc))
            return 504, {"error": str(exc)}
        except WritebackError as exc:
            self.store.mark_recovery_required(run_id, str(exc))
            return 500, {"error": str(exc)}
        except Exception as exc:
            self.store.mark_recovery_required(run_id, str(exc))
            return 500, {"error": f"unmount failed: {exc}"}

    def handle_session_status(self, user_id: str, session_id: str) -> Tuple[int, Dict[str, Any]]:
        try:
            user_id = _validate_uuid(user_id, "userId")
            session_id = _validate_session_id(session_id)
        except ValueError as exc:
            return 400, {"error": str(exc)}
        state, run_id = self.store.session_status(user_id, session_id)
        return 200, {"state": state, "runId": run_id}


def build_server(app: MountServiceApp, host: str, port: int, cert: str, key: str, client_ca: str) -> ThreadingHTTPServer:
    class Handler(BaseHTTPRequestHandler):
        def _send(self, code: int, body: Dict[str, Any]) -> None:
            raw = json.dumps(body, ensure_ascii=False).encode("utf-8")
            self.send_response(code)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(raw)))
            self.end_headers()
            self.wfile.write(raw)

        def do_POST(self) -> None:
            length = int(self.headers.get("Content-Length", "0"))
            raw = self.rfile.read(length) if length > 0 else b"{}"
            if self.path == "/v1/mounts":
                code, body = app.handle_mount(json.loads(raw.decode("utf-8")))
                self._send(code, body)
                return
            if self.path.startswith("/v1/mounts/") and self.path.endswith("/unmount"):
                run_id = self.path[len("/v1/mounts/") : -len("/unmount")]
                code, body = app.handle_unmount(run_id)
                self._send(code, body)
                return
            self._send(404, {"error": "not found"})

        def do_GET(self) -> None:
            if self.path.startswith("/v1/sessions/") and self.path.endswith("/status"):
                middle = self.path[len("/v1/sessions/") : -len("/status")]
                parts = middle.split("/")
                if len(parts) == 2:
                    code, body = app.handle_session_status(parts[0], parts[1])
                    self._send(code, body)
                    return
            self._send(404, {"error": "not found"})

        def log_message(self, fmt: str, *args: Any) -> None:
            pass

    server = ThreadingHTTPServer((host, port), Handler)
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    ctx.minimum_version = ssl.TLSVersion.TLSv1_2
    ctx.load_cert_chain(certfile=cert, keyfile=key)
    ctx.load_verify_locations(cafile=client_ca)
    ctx.verify_mode = ssl.CERT_REQUIRED
    server.socket = ctx.wrap_socket(server.socket, server_side=True)
    return server


def main() -> None:
    store = MountStateStore(
        Path(os.environ.get("STATE_DIR", "/var/lib/sandbox-mount/state")),
        Path(os.environ.get("MOUNT_BASE_DIR", "/var/lib/sandbox-mount/runs")),
    )
    config = RcloneConfig(
        endpoint=os.environ["S3_ENDPOINT"],
        region=os.environ.get("S3_REGION", "us-east-1"),
        bucket=os.environ.get("S3_BUCKET", "data-agent-exports"),
        path_style=os.environ.get("S3_PATH_STYLE", "true").lower() == "true",
    )
    app = MountServiceApp(
        store,
        RcloneManager(config),
        flush_timeout_seconds=int(os.environ.get("FLUSH_TIMEOUT_SECONDS", "120")),
    )
    server = build_server(
        app,
        os.environ.get("BIND_HOST", "0.0.0.0"),
        int(os.environ.get("BIND_PORT", "8443")),
        os.environ["TLS_CERT"],
        os.environ["TLS_KEY"],
        os.environ["TLS_CLIENT_CA"],
    )
    server.serve_forever()


if __name__ == "__main__":
    main()
