import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

ENTRY = Path(__file__).resolve().parents[1] / "runner.py"


class RunnerTest(unittest.TestCase):
    def run_code(self, code, exit_code=0):
        with tempfile.TemporaryDirectory() as tmp:
            work = Path(tmp)
            for name in ("script", "output"):
                (work / name).mkdir()
            (work / "script/main.py").write_text(code, encoding="utf8")
            proc = subprocess.run([sys.executable, ENTRY], cwd=work, capture_output=True, timeout=8)
            self.assertEqual(exit_code, proc.returncode, proc.stderr)
            result = json.loads(proc.stdout)
            self.assertEqual(exit_code, result["exitCode"])
            return result

    def test_output_and_exit(self):
        result = self.run_code("open('output/ok', 'w').write('yes'); print('成功')")
        self.assertEqual("成功\n", result["stdout"])
        result = self.run_code("import sys; print('error', file=sys.stderr); sys.exit(3)", 3)
        self.assertEqual("error\n", result["stderr"])

    def test_drains_both_streams(self):
        result = self.run_code("import sys; print('中文A'*20000); print('错误B'*20000,file=sys.stderr)")
        for text in (result["stdout"], result["stderr"]):
            self.assertLessEqual(len(text.encode("utf8")), 8192)
            self.assertTrue(text.endswith("[已截断]"))
            self.assertNotIn("\ufffd", text)
