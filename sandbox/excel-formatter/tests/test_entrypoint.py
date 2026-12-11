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
