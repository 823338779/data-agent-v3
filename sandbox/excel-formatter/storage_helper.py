from __future__ import annotations

import os
import sys
import time
from pathlib import Path


def build_s3_client():
    import boto3
    from botocore.config import Config

    endpoint = os.environ.get("S3_ENDPOINT")
    region = os.environ.get("S3_REGION", "us-east-1")
    path_style = os.environ.get("S3_PATH_STYLE", "true").lower() == "true"
    return boto3.client(
        "s3",
        endpoint_url=endpoint,
        region_name=region,
        aws_access_key_id=os.environ.get("S3_ACCESS_KEY"),
        aws_secret_access_key=os.environ.get("S3_SECRET_KEY"),
        config=Config(s3={"addressing_style": "path" if path_style else "virtual"}),
    )


def fetch() -> None:
    bucket = os.environ["S3_BUCKET"]
    raw_prefix = os.environ["S3_RAW_PREFIX"]
    script_key = os.environ["S3_SCRIPT_KEY"]
    input_dir = Path(os.environ.get("EXPORT_INPUT_DIR", "/work/input"))
    script_dir = Path(os.environ.get("EXPORT_SCRIPT_DIR", "/work/script"))
    input_dir.mkdir(parents=True, exist_ok=True)
    script_dir.mkdir(parents=True, exist_ok=True)

    client = build_s3_client()
    paginator = client.get_paginator("list_objects_v2")
    for page in paginator.paginate(Bucket=bucket, Prefix=raw_prefix):
        for obj in page.get("Contents", []):
            key = obj["Key"]
            name = Path(key).name
            if not name:
                continue
            client.download_file(bucket, key, str(input_dir / name))

    client.download_file(bucket, script_key, str(script_dir / "format.py"))


def upload() -> None:
    output_dir = Path(os.environ.get("EXPORT_OUTPUT_DIR", "/work/output"))
    status_file = output_dir / "_STATUS"
    poll_interval = float(os.environ.get("UPLOADER_POLL_SECONDS", "0.5"))

    while not status_file.exists():
        time.sleep(poll_interval)

    if status_file.is_symlink():
        raise ValueError("Refusing to read symlink _STATUS file")
    status = status_file.read_text(encoding="utf-8").strip()
    if not status.startswith("OK"):
        return

    bucket = os.environ["S3_BUCKET"]
    output_prefix = os.environ["S3_OUTPUT_PREFIX"]
    if not output_prefix.endswith("/"):
        output_prefix += "/"

    files_to_upload = []
    for path in sorted(output_dir.iterdir()):
        if path.name.startswith("_STATUS"):
            continue
        if path.is_symlink():
            raise ValueError(f"Refusing to upload symlink in output directory: {path.name}")
        if not path.is_file():
            continue
        files_to_upload.append(path)

    client = build_s3_client()
    for path in files_to_upload:
        client.upload_file(str(path), bucket, output_prefix + path.name)


if __name__ == "__main__":
    mode = sys.argv[1] if len(sys.argv) > 1 else ""
    if mode == "fetch":
        fetch()
    elif mode == "upload":
        upload()
    else:
        raise SystemExit(f"Unknown mode: {mode}")
