import os
import subprocess
import sys
from pathlib import Path

SANDBOX_DIR = Path(__file__).resolve().parents[1]


def test_entrypoint_writes_failed_status_on_crash(tmp_path: Path):
    script_path = tmp_path / "format.py"
    output_dir = tmp_path / "output"
    output_dir.mkdir()
    script_path.write_text('raise RuntimeError("boom")\n', encoding="utf-8")

    env = os.environ.copy()
    env["EXPORT_SCRIPT_PATH"] = str(script_path)
    env["EXPORT_OUTPUT_DIR"] = str(output_dir)
    env["PYTHON_BIN"] = sys.executable

    completed = subprocess.run(
        ["sh", str(SANDBOX_DIR / "entrypoint.sh")],
        env=env,
        capture_output=True,
        text=True,
    )
    assert completed.returncode != 0
    status_file = output_dir / "_STATUS"
    assert status_file.exists()
    assert status_file.read_text(encoding="utf-8").strip().startswith("FAILED:")


def test_storage_helper_uploader_exits_immediately_on_failed_status(tmp_path: Path):
    output_dir = tmp_path / "output"
    output_dir.mkdir()
    (output_dir / "_STATUS").write_text("FAILED:1\n", encoding="utf-8")

    env = os.environ.copy()
    env["EXPORT_OUTPUT_DIR"] = str(output_dir)
    env["S3_BUCKET"] = "unused-bucket"
    env["S3_OUTPUT_PREFIX"] = "output/job-1/"

    completed = subprocess.run(
        [sys.executable, str(SANDBOX_DIR / "storage_helper.py"), "upload"],
        env=env,
        capture_output=True,
        text=True,
        timeout=10,
    )
    assert completed.returncode == 0


def test_storage_helper_rejects_symlink_in_output(tmp_path: Path):
    secret_file = tmp_path / "secret.txt"
    secret_file.write_text("S3_SECRET_KEY=super-secret", encoding="utf-8")
    output_dir = tmp_path / "output"
    output_dir.mkdir()
    (output_dir / "_STATUS").write_text("OK\n", encoding="utf-8")
    os.symlink(secret_file, output_dir / "sales.xlsx")

    sys.path.insert(0, str(SANDBOX_DIR))
    import storage_helper

    uploaded = []

    class FakeClient:
        def upload_file(self, filename, bucket, key):
            uploaded.append((filename, bucket, key))

    env_backup = {k: os.environ.get(k) for k in ("EXPORT_OUTPUT_DIR", "S3_BUCKET", "S3_OUTPUT_PREFIX")}
    os.environ["EXPORT_OUTPUT_DIR"] = str(output_dir)
    os.environ["S3_BUCKET"] = "test-bucket"
    os.environ["S3_OUTPUT_PREFIX"] = "output/job-1/"
    orig_builder = storage_helper.build_s3_client
    storage_helper.build_s3_client = lambda: FakeClient()
    try:
        try:
            storage_helper.upload()
            raised = False
        except ValueError as err:
            raised = "symlink" in str(err).lower()
        assert raised, "upload() must reject symlinks in /work/output"
        assert uploaded == []
    finally:
        storage_helper.build_s3_client = orig_builder
        for k, v in env_backup.items():
            if v is None:
                os.environ.pop(k, None)
            else:
                os.environ[k] = v

