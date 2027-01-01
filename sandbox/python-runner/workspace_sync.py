import os
import stat
import sys
from pathlib import Path


def storage():
    import boto3
    from botocore.config import Config

    style = "path" if os.environ.get("S3_PATH_STYLE", "true").lower() == "true" else "virtual"
    kwargs = dict(
        endpoint_url=os.environ["S3_ENDPOINT"],
        region_name=os.environ.get("S3_REGION", "us-east-1"),
        aws_access_key_id=os.environ["S3_ACCESS_KEY"],
        aws_secret_access_key=os.environ["S3_SECRET_KEY"],
        config=Config(s3={"addressing_style": style}),
    )
    token = os.environ.get("S3_SESSION_TOKEN")
    if token:
        kwargs["aws_session_token"] = token
    return boto3.client("s3", **kwargs)


def _list_keys(client, bucket: str, prefix: str) -> list[str]:
    keys: list[str] = []
    token = None
    while True:
        params = dict(Bucket=bucket, Prefix=prefix)
        if token:
            params["ContinuationToken"] = token
        resp = client.list_objects_v2(**params)
        for item in resp.get("Contents", []):
            key = item["Key"]
            if key.startswith(prefix) and len(key) > len(prefix) and not key.endswith("/"):
                keys.append(key)
        if not resp.get("IsTruncated"):
            break
        token = resp.get("NextContinuationToken")
    return keys


def _safe_rel(rel: str) -> Path:
    path = Path(rel)
    if path.is_absolute() or ".." in path.parts:
        raise ValueError(f"invalid relative path: {rel}")
    return path


def pull(client, bucket: str, prefix: str, workspace: Path) -> None:
    workspace.mkdir(parents=True, exist_ok=True)
    for key in _list_keys(client, bucket, prefix):
        rel = _safe_rel(key[len(prefix):])
        target = workspace / rel
        target.parent.mkdir(parents=True, exist_ok=True)
        with target.open("wb") as out:
            client.download_fileobj(bucket, key, out)


def push(client, bucket: str, prefix: str, workspace: Path) -> None:
    local_keys: set[str] = set()
    if workspace.exists():
        for root, _, files in os.walk(workspace, followlinks=False):
            for name in files:
                full = Path(root) / name
                if not stat.S_ISREG(full.lstat().st_mode):
                    continue
                rel = full.relative_to(workspace).as_posix()
                key = prefix + rel
                local_keys.add(key)
                with full.open("rb") as stream:
                    client.upload_fileobj(stream, bucket, key)

    remote_keys = _list_keys(client, bucket, prefix)
    to_delete = [{"Key": key} for key in remote_keys if key not in local_keys]
    for start in range(0, len(to_delete), 1000):
        client.delete_objects(Bucket=bucket, Delete={"Objects": to_delete[start : start + 1000]})


def main() -> int:
    if len(sys.argv) != 2 or sys.argv[1] not in ("pull", "push"):
        print("USAGE")
        return 1
    mode = sys.argv[1]
    workspace = Path(os.environ.get("WORKSPACE_DIR", "/workspace"))
    try:
        client = storage()
        bucket = os.environ["S3_BUCKET"]
        prefix = os.environ["S3_WORKSPACE_PREFIX"]
        if mode == "pull":
            pull(client, bucket, prefix, workspace)
        else:
            push(client, bucket, prefix, workspace)
        return 0
    except Exception:
        print("SYNC_FAILED")
        return 1


if __name__ == "__main__":
    sys.exit(main())
