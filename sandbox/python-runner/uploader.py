import os
import stat
import sys
from contextlib import ExitStack
from pathlib import Path


class InvalidOutput(ValueError):
    pass


def upload(client, bucket: str, prefix: str, directory: Path) -> None:
    files = {}
    total = 0
    with ExitStack() as stack:
        for path in directory.iterdir():
            if len(files) == 10:
                raise InvalidOutput("FILE_COUNT")
            if "\\" in path.name or any(ord(c) < 32 or ord(c) == 127 for c in path.name):
                raise InvalidOutput("FILE_NAME")
            if not stat.S_ISREG(path.lstat().st_mode):
                raise InvalidOutput("FILE_TYPE")
            fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
            stack.callback(os.close, fd)
            info = os.fstat(fd)
            if not stat.S_ISREG(info.st_mode):
                raise InvalidOutput("FILE_TYPE")
            if info.st_size > 10 * 1024 ** 2:
                raise InvalidOutput("FILE_SIZE")
            total += info.st_size
            if total > 20 * 1024 ** 2:
                raise InvalidOutput("TOTAL_SIZE")
            files[path.name] = fd
        for name, fd in sorted(files.items()):
            with os.fdopen(fd, "rb", closefd=False) as stream:
                client.upload_fileobj(stream, bucket, prefix + name)


def storage():
    import boto3
    from botocore.config import Config

    style = "path" if os.environ["S3_PATH_STYLE"] == "true" else "virtual"
    kwargs = dict(
        endpoint_url=os.environ["S3_ENDPOINT"],
        region_name=os.environ["S3_REGION"],
        aws_access_key_id=os.environ["S3_ACCESS_KEY"],
        aws_secret_access_key=os.environ["S3_SECRET_KEY"],
        config=Config(s3={"addressing_style": style}),
    )
    token = os.environ.get("S3_SESSION_TOKEN")
    if token:
        kwargs["aws_session_token"] = token
    return boto3.client("s3", **kwargs)


def main():
    try:
        upload(storage(), os.environ["S3_BUCKET"], os.environ["S3_OUTPUT_PREFIX"], Path("/work/output"))
        return 0
    except InvalidOutput as error:
        print(str(error))
    except Exception:
        print("UPLOAD_FAILED")
    return 1


if __name__ == "__main__":
    sys.exit(main())
