"""从聊天 HTTP 入口验证 Git 工具的轮次快照、读取边界和跨会话记忆。"""
import io
import json
import threading
import unittest
import zipfile
from concurrent.futures import ThreadPoolExecutor
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from uuid import uuid4

from test_chat import BackendTest, ModelHandler, api

QUESTION = "列出文档，搜索 status，再读取对应段落。"
DOCUMENT = "docs/release notes.txt"
BRANCH = "release/docs"
BRANCH_PATH = "/repos/fixture/manual/branches/release%2Fdocs"
ZIP_PATH = "/repos/fixture/manual/zipball/"
BEFORE, AFTER = "a" * 40, "b" * 40


def snapshot_zip(sha, content):
    buffer = io.BytesIO()
    prefix = f"fixture-manual-{sha[:7]}/"
    with zipfile.ZipFile(buffer, "w", zipfile.ZIP_DEFLATED) as archive:
        archive.writestr(prefix, "")
        archive.writestr(prefix + DOCUMENT, content)
        archive.writestr(prefix + "docs/index.bin", b"\x00\xff")
        archive.writestr(prefix + "docs/history.txt", "entry\n" * 205)
        archive.writestr(prefix + "other.txt", "status: unrelated\n")
    return buffer.getvalue()


class GithubHandler(BaseHTTPRequestHandler):
    def do_GET(self):
        self.server.requests.append(self.path)
        if self.headers.get("Authorization") != "Bearer fixture-only":
            self.send_error(401)
        elif self.path == BRANCH_PATH and self.server.head is not None:
            data = json.dumps({"name": BRANCH, "commit": {"sha": self.server.head}}).encode()
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)
        elif self.path in (ZIP_PATH + BEFORE, ZIP_PATH + AFTER):
            sha = self.path.removeprefix(ZIP_PATH)
            self.send_response(302)
            self.send_header("Location", f"{self.server.download_url}/signed/{sha}")
            self.end_headers()
        else:
            self.send_error(404)

    def log_message(self, *_):
        pass


class ArchiveHandler(BaseHTTPRequestHandler):
    def do_GET(self):
        self.server.requests.append((self.path, self.headers.get("Authorization")))
        archive = self.server.archives.get(self.path)
        if archive is None:
            self.send_error(404)
            return
        self.send_response(200)
        self.send_header("Content-Type", "application/zip")
        self.send_header("Content-Length", str(len(archive)))
        self.end_headers()
        self.wfile.write(archive)

    def log_message(self, *_):
        pass


class GitModelHandler(ModelHandler):
    def next_tool(self, messages):
        user_index = max(i for i, message in enumerate(messages) if message["role"] == "user")
        if messages[user_index]["content"] != QUESTION:
            return super().next_tool(messages)
        steps = sum(message["role"] == "tool" for message in messages[user_index + 1:])
        if steps == 0:
            return "git_list", {"path": "docs"}
        if steps == 1:
            # 首次工具结果已传回模型，此时让另一个客户端更新远端分支并运行新轮次。
            self.server.list_returned.set()
            assert self.server.continue_search.wait(20), "远端未完成更新"
            return "git_search", {"path": "docs", "query": "status:"}
        if steps == 2:
            return "git_read", {"path": DOCUMENT, "startLine": 2, "endLine": 3}


class DataToolTest(BackendTest):
    model_handler = GitModelHandler

    def session(self):
        return "/" + api(self.port, "", {})["id"] + "/turns"

    def call(self, session, tool, args, status="success"):
        question = "tool-fixture " + json.dumps([tool, args])
        turn = api(self.port, session, {"requestId": str(uuid4()), "question": question})
        self.assertEqual([tool], [entry["name"] for entry in turn["tools"]])
        trace = turn["tools"][0]
        self.assertEqual(status, trace["status"], trace["result"])
        return json.loads(trace["result"])

    def start_fixture(self, handler):
        server = ThreadingHTTPServer(("127.0.0.1", 0), handler)
        server.requests = []
        self.addCleanup(server.server_close)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        self.addCleanup(server.shutdown)
        return server

    def test_git_tools_pin_one_commit_per_turn(self):
        downloads = self.start_fixture(ArchiveHandler)
        downloads.archives = {"/signed/" + BEFORE: snapshot_zip(BEFORE, "header\nstatus: draft\n草案\n"),
                              "/signed/" + AFTER: snapshot_zip(AFTER, "header\nstatus: final\n定稿\n")}
        github = self.start_fixture(GithubHandler)
        github.head = BEFORE
        github.download_url = f"http://127.0.0.1:{downloads.server_port}"
        self.env.update(CHAT_GIT_REPOSITORY="fixture/manual", CHAT_GIT_BRANCH=BRANCH,
                        CHAT_GIT_CACHE=str(self.workdir / "archives"), CHAT_GITHUB_TOKEN="fixture-only",
                        CHAT_GITHUB_API_URL=f"http://127.0.0.1:{github.server_port}")
        self.model.list_returned = threading.Event()
        self.model.continue_search = threading.Event()
        self.start_backend()
        first, second = self.session(), self.session()
        with ThreadPoolExecutor(max_workers=1) as pool:
            running = pool.submit(lambda: list(self.stream_events(first, QUESTION)))
            try:
                self.assertTrue(self.model.list_returned.wait(20), "模型未收到首次 git_list")
                self.assertEqual([BRANCH_PATH, ZIP_PATH + BEFORE], github.requests)
                github.head = AFTER
                newer = self.call(second, "git_read", {"path": DOCUMENT})
                self.assertEqual(AFTER, newer["commitSha"])
                self.assertEqual(["header", "status: final", "定稿"], [r["text"] for r in newer["data"]["lines"]])
            finally:
                self.model.continue_search.set()
            events = running.result(timeout=20)
        traces = [event["data"] for event in events if event["type"] == "tool"]
        self.assertEqual([BRANCH_PATH, ZIP_PATH + BEFORE, BRANCH_PATH, ZIP_PATH + AFTER], github.requests)
        self.assertEqual([("/signed/" + BEFORE, None), ("/signed/" + AFTER, None)], downloads.requests)
        self.assertEqual("done", events[-1]["type"])
        self.assertEqual(traces, events[-1]["data"]["tools"])
        self.assertEqual(["git_list", "git_search", "git_read"], [step["name"] for step in traces])
        self.assertEqual(["success"] * 3, [step["status"] for step in traces])
        results = [json.loads(step["result"]) for step in traces]
        self.assertEqual([(BEFORE, BRANCH)] * 3, [(r["commitSha"], r["branch"]) for r in results])
        listing, search, excerpt = [r["data"] for r in results]
        self.assertIn({"path": DOCUMENT, "type": "file"}, listing["entries"])
        self.assertEqual([{"path": DOCUMENT, "line": 2, "text": "status: draft",
                           "before": "header", "after": "草案"}], search["matches"])
        self.assertEqual((2, 3, 3), (excerpt["startLine"], excerpt["endLine"], excerpt["totalLines"]))
        self.assertEqual([{"line": 2, "text": "status: draft"}, {"line": 3, "text": "草案"}], excerpt["lines"])
        self.assertEqual(AFTER, self.call(first, "git_read", {"path": DOCUMENT})["commitSha"])
        self.assertEqual([BRANCH_PATH], github.requests[4:])

        root = self.call(first, "git_list", {})["data"]
        self.assertIn({"path": "docs", "type": "directory"}, root["entries"])
        suffix = self.call(first, "git_list", {"offset": 1})["data"]
        self.assertEqual(root["entries"][1:], suffix["entries"])
        names = self.call(first, "git_search", {"query": "release", "target": "path"})["data"]
        self.assertEqual([{"path": DOCUMENT}], names["matches"])
        empty = self.call(first, "git_search", {"query": str(uuid4())})["data"]
        self.assertEqual([], empty["matches"])
        self.assertIsNone(empty.get("nextOffset"))
        by_name = self.call(first, "git_search", {"query": "release notes.txt", "path": "docs"})["data"]
        self.assertEqual([], by_name["matches"])
        self.assertEqual(DOCUMENT, by_name["suggestedPath"])
        scope = {"query": "entry", "path": "docs"}
        page = self.call(first, "git_search", scope)["data"]
        self.assertGreater(page["nextOffset"], 0)
        next_page = self.call(first, "git_search", dict(scope, offset=page["nextOffset"]))["data"]
        self.assertTrue(next_page["matches"])
        self.assertEqual(list(range(1, len(page["matches"]) + len(next_page["matches"]) + 1)),
                         [m["line"] for m in page["matches"] + next_page["matches"]])
        read = self.call(first, "git_read", {"path": "docs/history.txt"})["data"]
        self.assertEqual(205, read["totalLines"])
        self.assertLess(read["endLine"], 205)
        self.assertEqual(read["endLine"] + 1, read["nextLine"])
        tail = self.call(first, "git_read", {"path": "docs/history.txt", "startLine": read["nextLine"]})["data"]
        self.assertEqual(205, tail["endLine"])
        self.assertIsNone(tail.get("nextLine"))
        self.assertEqual(list(range(1, 206)), [r["line"] for r in read["lines"] + tail["lines"]])

        for args, code in [({"path": "../outside"}, "INVALID_PATH"), ({"path": "missing"}, "NOT_FOUND"),
                           ({"path": "docs/index.bin"}, "NOT_TEXT"), ({"path": DOCUMENT, "startLine": 0}, "INVALID_ARGUMENT")]:
            with self.subTest(args=args):
                error = self.call(first, "git_read", args, "failed")
                self.assertEqual((code, AFTER, BRANCH), (error["code"], error["commitSha"], error["branch"]))
                self.assertTrue(error["message"])
        invalid = "tool-fixture " + json.dumps(["git_search", {"query": "entry", "path": "missing"}])
        events = list(self.stream_events(first, invalid))
        (failure,) = [event["data"] for event in events if event["type"] == "tool"]
        self.assertEqual("failed", failure["status"])
        self.assertEqual("NOT_FOUND", json.loads(failure["result"])["code"])
        self.assertEqual("done", events[-1]["type"])
        self.assertEqual([failure], api(self.port, first)[-1]["tools"])
        github.head = None
        unavailable = self.call(first, "git_search", {"query": "entry"}, "failed")
        self.assertEqual("REPOSITORY_UNAVAILABLE", unavailable["code"])

    def test_memory_survives_restart(self):
        self.env.update(CHAT_GIT_REPOSITORY="", CHAT_GIT_BRANCH="")
        process = self.start_backend()
        first, second = self.session(), self.session()
        self.assertEqual("REPOSITORY_UNAVAILABLE", self.call(first, "git_list", {}, "failed")["code"])
        self.assertEqual("added", self.call(first, "memory", {"action": "add", "content": "使用公制"})["operation"])
        self.assertEqual("updated", self.call(second, "memory", {"action": "edit", "old_string": "公制",
                                                                  "new_string": "米制"})["operation"])
        self.stop(process)
        self.start_backend()
        self.assertEqual("使用米制", self.call(first, "memory", {"action": "read"})["content"])


if __name__ == "__main__":
    unittest.main()
