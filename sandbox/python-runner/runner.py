import json
import os
import subprocess
import sys
from concurrent.futures import ThreadPoolExecutor

LIMIT = 8192
MARK = "[已截断]"
DEFAULT_SCRIPT = "/work/script/main.py"
DEFAULT_WORKDIR = "/workspace"


def capture(pipe):
    data = pipe.read(LIMIT + 1)
    while pipe.read(65536):
        pass
    if len(data) > LIMIT:
        return data[:LIMIT - len(MARK.encode())].decode(errors="ignore") + MARK
    return data.decode(errors="ignore")


def main() -> int:
    script = sys.argv[1] if len(sys.argv) > 1 else DEFAULT_SCRIPT
    workdir = sys.argv[2] if len(sys.argv) > 2 else os.environ.get("SANDBOX_WORKDIR", DEFAULT_WORKDIR)
    with subprocess.Popen([sys.executable, "-I", script],
                          cwd=workdir,
                          stdout=subprocess.PIPE, stderr=subprocess.PIPE) as child:
        with ThreadPoolExecutor(max_workers=2) as readers:
            out = readers.submit(capture, child.stdout)
            err = readers.submit(capture, child.stderr)
            code = child.wait()
            if code < 0:
                code = 128 - code
            print(json.dumps(dict(exitCode=code, stdout=out.result(), stderr=err.result()),
                             ensure_ascii=False), flush=True)
    return code


if __name__ == "__main__":
    sys.exit(main())
