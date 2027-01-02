import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import MagicMock, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import runner

ENTRY = Path(__file__).resolve().parents[1] / "runner.py"


class RunnerTest(unittest.TestCase):
    def run_code(self, code, exit_code=0, check=None):
        with tempfile.TemporaryDirectory() as tmp:
            work = Path(tmp)
            workspace = work / "workspace"
            for name in ("script", "workspace"):
                (work / name).mkdir()
            script = work / "script/main.py"
            script.write_text(code, encoding="utf8")
            proc = subprocess.run([sys.executable, str(ENTRY), str(script), str(workspace)],
                                  cwd=work, capture_output=True, timeout=8)
            self.assertEqual(exit_code, proc.returncode, proc.stderr)
            result = json.loads(proc.stdout)
            self.assertEqual(exit_code, result["exitCode"])
            if check is not None:
                check(workspace)
            return result

    def test_output_and_exit(self):
        result = self.run_code(
            "import os; open('ok.txt', 'w').write(os.getcwd()); print('ok')",
            check=lambda ws: self.assertEqual(str(ws.resolve()), (ws / "ok.txt").read_text().strip()),
        )
        self.assertEqual("ok", result["stdout"].strip())
        result = self.run_code("import sys; print('error', file=sys.stderr); sys.exit(3)", 3)
        self.assertEqual("error", result["stderr"].strip())

    def test_drains_both_streams(self):
        result = self.run_code("import sys; print('A'*20000); print('B'*20000,file=sys.stderr)")
        for text in (result["stdout"], result["stderr"]):
            self.assertLessEqual(len(text.encode("utf8")), 8192)
            self.assertTrue(text.endswith("[已截断]"))
            self.assertNotIn("\ufffd", text)

    def test_runs_script_with_default_workspace_cwd(self):
        child = MagicMock()
        child.__enter__.return_value = child
        child.stdout.read.return_value = b""
        child.stderr.read.return_value = b""
        child.wait.return_value = 0
        with patch.object(sys, "argv", [str(ENTRY)]):
            with patch.dict("os.environ", {}, clear=True):
                with patch("runner.subprocess.Popen", return_value=child) as popen:
                    with patch("builtins.print"):
                        self.assertEqual(0, runner.main())
        popen.assert_called_once_with(
            [sys.executable, "-I", "/work/script/main.py"],
            cwd="/workspace",
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
        )
