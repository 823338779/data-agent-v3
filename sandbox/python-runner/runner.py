import json
import subprocess
import sys
from concurrent.futures import ThreadPoolExecutor

LIMIT = 8192
MARK = "[已截断]"


def capture(pipe):
    data = pipe.read(LIMIT + 1)
    while pipe.read(65536):
        pass
    if len(data) > LIMIT:
        return data[:LIMIT - len(MARK.encode())].decode(errors="ignore") + MARK
    return data.decode(errors="ignore")


DEFAULT_SCRIPT = "/work/script/main.py"


def main() -> int:
    script = sys.argv[1] if len(sys.argv) > 1 else DEFAULT_SCRIPT
    with subprocess.Popen([sys.executable, "-I", script],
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
