"""从聊天 HTTP 入口验证 Git 工具的轮次快照、读取边界和跨会话记忆。"""
import hashlib
import json
import threading
import unittest
from concurrent.futures import ThreadPoolExecutor
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, quote, urlsplit
from uuid import uuid4

from test_chat import BackendTest, ModelHandler, api

QUESTION = "列出文档，搜索 status，再读取对应段落。"
DOCUMENT = "docs/release notes.txt"
BRANCH = "release/docs"
REMOTE = {"repository": "fixture/manual", "branch": BRANCH}
SWITCH = "查询不同分支和仓库，再返回原仓库。"
BRANCH_PATH = "/repos/fixture/manual/branches/release%2Fdocs"
TREE_PATH = "/repos/fixture/manual/git/trees/"
RAW_PATH = "/repos/fixture/manual/raw/"
BEFORE, AFTER = "a" * 40, "b" * 40


def oid(value):
    return hashlib.sha1(value.encode()).hexdigest()


class GiteaHandler(BaseHTTPRequestHandler):
    def do_GET(self):
        if not self.path.startswith("/forge/api/v1/"):
            self.send_error(404)
            return
        request = self.path.removeprefix("/forge/api/v1")
        self.server.requests.append(request)
        if self.headers.get("Authorization") != "token fixture-only":
            self.send_error(401)
            return
        head = self.server.head
        extra_heads = getattr(self.server, "extra_heads", {})
        head = extra_heads.get(request, head)
        url = urlsplit(request)
        next_link = None
        if url.path == "/repos/fixture/manual/branches":
            page = int(parse_qs(url.query)["page"][0])
            branches = {1: [{"name": "main"}], 2: [{"name": BRANCH}]}
            payload = branches.get(page, [])
            if page == 1:
                next_link = '</forge/api/v1/repos/fixture/manual/branches?limit=30&page=2>; rel="next"'
        elif (request == BRANCH_PATH or request in extra_heads) and head:
            payload = {"commit": {"id": head}}
        elif url.path in self.server.trees:
            entries = self.server.trees[url.path]
            page = int(parse_qs(url.query)["page"][0])
            payload = {"tree": entries[(page - 1) * 2:page * 2], "page": page,
                       "total_count": len(entries), "truncated": page * 2 < len(entries)}
        elif request in self.server.files:
            payload = self.server.files[request]
        else:
            self.send_error(404)
            return
        data = payload if isinstance(payload, bytes) else json.dumps(payload).encode()
        self.send_response(200)
        if next_link:
            self.send_header("Link", next_link)
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def log_message(self, *_):
        pass


def serve_commit(server, sha, document, repository="fixture/manual"):
    base = f"/repos/{repository}/git"
    def entry(name, kind, object_id):
        return {"path": name, "type": kind, "mode": "040000" if kind == "tree" else "100644", "sha": object_id}

    def blob(path, data):
        object_id = hashlib.sha1(data).hexdigest()
        server.files[f"/repos/{repository}/raw/{quote(path)}?ref={sha}"] = data
        return entry(path.split("/")[-1], "blob", object_id)

    server.trees[base + "/trees/" + sha] = [
        entry("docs", "tree", oid(sha + "/docs")), blob("other.txt", b"status: unrelated\n")]
    server.trees[base + "/trees/" + oid(sha + "/docs")] = [
        blob("docs/release notes.txt", document.encode()), blob("docs/index.bin", b"\x00\xff"),
        blob("docs/history.txt", b"entry\n" * 205)]


class GitModelHandler(ModelHandler):
    def next_tool(self, messages):
        user_index = max(i for i, message in enumerate(messages) if message["role"] == "user")
        steps = sum(message["role"] == "tool" for message in messages[user_index + 1:])
        if messages[user_index]["content"] == SWITCH:
            calls = [REMOTE, dict(REMOTE, branch="main"), {"repository": "other/manual", "branch": BRANCH},
                     {"branch": BRANCH}, dict(REMOTE, repository="git@127.0.0.1:fixture/manual.git")]
            if steps < len(calls):
                return "git_read", dict(calls[steps], path=DOCUMENT)
            return None
        if messages[user_index]["content"] != QUESTION:
            return super().next_tool(messages)
        if steps == 0:
            return "git_list", {**REMOTE, "path": "docs"}
        if steps == 1:
            # 首次工具结果已传回模型，此时让另一个客户端更新远端分支并运行新轮次。
            self.server.list_returned.set()
            assert self.server.continue_search.wait(20), "远端未完成更新"
            return "git_search", {**REMOTE, "path": "docs", "query": "status:"}
        if steps == 2:
            return "git_read", {**REMOTE, "path": DOCUMENT, "startLine": 2, "endLine": 3}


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

    def git(self, session, tool, args, status="success"):
        return self.call(session, tool, {**REMOTE, **args}, status)

    def start_fixture(self, handler):
        server = ThreadingHTTPServer(("127.0.0.1", 0), handler)
        server.requests = []
        self.addCleanup(server.server_close)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        self.addCleanup(server.shutdown)
        return server

    def test_discover_branches_without_selecting_a_branch(self):
        gitea = self.start_fixture(GiteaHandler)
        gitea.head = None
        gitea.trees, gitea.files = {}, {}
        web = f"http://127.0.0.1:{gitea.server_port}/forge"
        self.env.update(CHAT_GITEA_TOKEN="fixture-only", CHAT_GITEA_API_URL=web + "/api/v1")
        self.start_backend()
        session = self.session()
        args = {"repository": web + "/fixture/manual.git"}
        first = self.call(session, "git_branches", args)
        self.assertEqual("fixture/manual", first["repository"])
        self.assertEqual(["main"], first["data"]["branches"])
        second = self.call(session, "git_branches", dict(args, page=first["data"]["nextPage"]))
        self.assertEqual({"branches": [BRANCH]}, second["data"])
        empty = self.call(session, "git_branches", dict(args, page=3))
        self.assertEqual({"branches": []}, empty["data"])
        self.assertEqual(["repository"], self.call(session, "git_branches", {}, "failed")["missingFields"])
        self.assertEqual("INVALID_ARGUMENT", self.call(session, "git_branches", dict(args, page=0), "failed")["code"])
        self.assertEqual([f"/repos/fixture/manual/branches?limit=30&page={p}" for p in (1, 2, 3)], gitea.requests)

    def test_git_tools_pin_one_commit_per_turn(self):
        gitea = self.start_fixture(GiteaHandler)
        gitea.head = BEFORE
        gitea.trees, gitea.files = {}, {}
        serve_commit(gitea, BEFORE, "header\nstatus: draft\n草案\n")
        serve_commit(gitea, AFTER, "header\nstatus: final\n定稿\n")
        web = f"http://127.0.0.1:{gitea.server_port}/forge"
        self.env.update(CHAT_GITEA_TOKEN="fixture-only", CHAT_GITEA_API_URL=web + "/api/v1")
        self.model.list_returned = threading.Event()
        self.model.continue_search = threading.Event()
        self.start_backend()
        first, second = self.session(), self.session()
        with ThreadPoolExecutor(max_workers=1) as pool:
            running = pool.submit(lambda: list(self.stream_events(first, QUESTION)))
            try:
                self.assertTrue(self.model.list_returned.wait(20), "模型未收到首次 git_list")
                self.assertEqual([BRANCH_PATH, TREE_PATH + BEFORE + "?page=1",
                                  TREE_PATH + oid(BEFORE + "/docs") + "?page=1",
                                  TREE_PATH + oid(BEFORE + "/docs") + "?page=2"],
                                 gitea.requests)
                gitea.head = AFTER
                newer = self.git(second, "git_read", {"repository": web + "/fixture/manual.git", "path": DOCUMENT})
                self.assertEqual(AFTER, newer["commitSha"])
                self.assertEqual(["header", "status: final", "定稿"], [r["text"] for r in newer["data"]["lines"]])
            finally:
                self.model.continue_search.set()
            events = running.result(timeout=20)
        traces = [event["data"] for event in events if event["type"] == "tool"]
        self.assertEqual(2, gitea.requests.count(BRANCH_PATH))
        self.assertFalse(any(req.startswith(RAW_PATH + "other.txt") for req in gitea.requests))
        self.assertFalse((self.workdir / "archives").exists())
        self.assertFalse((self.workdir / "data" / "git-cache").exists())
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
        self.assertEqual(AFTER, self.git(first, "git_read", {"path": DOCUMENT})["commitSha"])

        root = self.git(first, "git_list", {})["data"]
        self.assertIn({"path": "docs", "type": "directory"}, root["entries"])
        suffix = self.git(first, "git_list", {"offset": 1})["data"]
        self.assertEqual(root["entries"][1:], suffix["entries"])
        start = len(gitea.requests)
        names = self.git(first, "git_search", {"query": "release", "target": "path"})["data"]
        self.assertEqual([{"path": DOCUMENT}], names["matches"])
        self.assertFalse(any(path.startswith(RAW_PATH) for path in gitea.requests[start:]))
        empty = self.git(first, "git_search", {"query": str(uuid4())})["data"]
        self.assertEqual([], empty["matches"])
        self.assertIsNone(empty.get("nextOffset"))
        by_name = self.git(first, "git_search", {"query": "release notes.txt", "path": "docs"})["data"]
        self.assertEqual([], by_name["matches"])
        self.assertEqual(DOCUMENT, by_name["suggestedPath"])
        scope = {"query": "entry", "path": "docs"}
        page = self.git(first, "git_search", scope)["data"]
        self.assertGreater(page["nextOffset"], 0)
        next_page = self.git(first, "git_search", dict(scope, offset=page["nextOffset"]))["data"]
        self.assertTrue(next_page["matches"])
        self.assertEqual(list(range(1, len(page["matches"]) + len(next_page["matches"]) + 1)),
                         [m["line"] for m in page["matches"] + next_page["matches"]])
        read = self.git(first, "git_read", {"path": "docs/history.txt"})["data"]
        self.assertEqual(205, read["totalLines"])
        self.assertLess(read["endLine"], 205)
        self.assertEqual(read["endLine"] + 1, read["nextLine"])
        tail = self.git(first, "git_read", {"path": "docs/history.txt", "startLine": read["nextLine"]})["data"]
        self.assertEqual(205, tail["endLine"])
        self.assertIsNone(tail.get("nextLine"))
        self.assertEqual(list(range(1, 206)), [r["line"] for r in read["lines"] + tail["lines"]])

        for args, code in [({"path": "../outside"}, "INVALID_PATH"), ({"path": "missing"}, "NOT_FOUND"),
                           ({"path": "docs/index.bin"}, "NOT_TEXT"), ({"path": DOCUMENT, "startLine": 0}, "INVALID_ARGUMENT")]:
            with self.subTest(args=args):
                error = self.git(first, "git_read", args, "failed")
                self.assertEqual((code, AFTER, BRANCH), (error["code"], error["commitSha"], error["branch"]))
                self.assertTrue(error["message"])
        invalid = "tool-fixture " + json.dumps(["git_search", {**REMOTE, "query": "entry", "path": "missing"}])
        events = list(self.stream_events(first, invalid))
        (failure,) = [event["data"] for event in events if event["type"] == "tool"]
        self.assertEqual("failed", failure["status"])
        self.assertEqual("NOT_FOUND", json.loads(failure["result"])["code"])
        self.assertEqual("done", events[-1]["type"])
        self.assertEqual([failure], api(self.port, first)[-1]["tools"])
        gitea.extra_heads = {"/repos/fixture/manual/branches/main": BEFORE,
                              "/repos/other/manual/branches/release%2Fdocs": "c" * 40}
        serve_commit(gitea, "c" * 40, "different repository", repository="other/manual")
        count = gitea.requests.count(BRANCH_PATH)
        switched = api(self.port, first, {"requestId": str(uuid4()), "question": SWITCH})
        replies = [json.loads(trace["result"]) for trace in switched["tools"]]
        self.assertEqual([AFTER, BEFORE, "c" * 40, None, AFTER], [r.get("commitSha") for r in replies])
        self.assertEqual("different repository", replies[2]["data"]["lines"][0]["text"])
        self.assertEqual(["repository"], replies[3]["missingFields"])
        self.assertEqual(count + 1, gitea.requests.count(BRANCH_PATH))

        start = len(gitea.requests)
        for tool, args, missing in [
                ("git_list", {}, ["repository", "branch"]),
                ("git_search", {"query": "entry", "repository": REMOTE["repository"], "branch": " "}, ["branch"]),
                ("git_read", {"path": DOCUMENT, "branch": BRANCH}, ["repository"])]:
            error = self.call(first, tool, args, "failed")
            self.assertEqual("MISSING_REMOTE_INFO", error["code"])
            self.assertEqual(missing, error["missingFields"])
            self.assertIn("向用户询问", error["message"])
        self.assertEqual(start, len(gitea.requests))
        gitea.head = None
        unavailable = self.git(first, "git_search", {"query": "entry"}, "failed")
        self.assertEqual("REPOSITORY_UNAVAILABLE", unavailable["code"])

    def test_memory_persists_on_restart_and_preserves_chat_history(self):
        with (self.workdir / "application.properties").open("a", encoding="utf-8") as config:
            config.write("spring.datasource.hikari.maximum-pool-size=1\n"
                         "spring.datasource.hikari.connection-timeout=1000\n")
        process = self.start_backend()
        first, second = self.session(), self.session()
        namespace = ["users", "local-user", "memories"]
        self.call(first, "saveMemory", {"namespace": namespace, "key": "units", "value": {"text": "使用公制"}})
        self.assertEqual({"text": "使用公制"}, self.call(second, "getMemory", {"namespace": namespace, "key": "units"})["value"])
        self.call(second, "saveMemory", {"namespace": namespace, "key": "units", "value": {"text": "使用米制"}})
        history = api(self.port, first)
        self.sql("UPDATE chat_memory SET content = 'legacy-memory-must-not-load', revision = revision + 1 WHERE id = 1")
        self.stop(process)
        self.start_backend()
        self.assertEqual(history, api(self.port, first))
        self.assertEqual({"message": "找到", "value": {"text": "使用米制"}},
                         self.call(first, "getMemory", {"namespace": namespace, "key": "units"}))
        third = self.session()
        self.assertEqual({"text": "使用米制"}, self.call(third, "getMemory", {"namespace": namespace, "key": "units"})["value"])
        self.assertEqual("使用米制", self.sql("SELECT value_json::jsonb->>'text' FROM spring_ai_store WHERE key_name = 'units'"))


if __name__ == "__main__":
    unittest.main()
