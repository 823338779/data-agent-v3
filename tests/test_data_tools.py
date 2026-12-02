"""从聊天 HTTP 入口验证静态环境、专用分支和跨会话记忆。"""
import json
import subprocess
import threading
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from uuid import uuid4

from test_chat import ASSET_QUESTION, BackendTest, api

ENVIRONMENT, BUILD = str(uuid4()), str(uuid4())
METRIC = "metric.demo.sales"
PLATFORM_RESULTS = {
    "search_assets": {"items": [{"name": "sales"}], "nextCursor": "upstream-page-2"},
    "search_metrics": {"items": [{"resourceId": METRIC}], "nextCursor": None},
    "get_metric_definition": {"resourceId": METRIC, "queryName": "sales", "label": "销售额",
                              "description": None, "queryNameUnique": True, "metricType": "SIMPLE",
                              "definition": "sum(amount)", "unit": "元"},
    "list_metric_dimensions": {"metrics": ["sales"], "dimensions": ["region"]},
    "read_resource_source": {"resourceId": METRIC, "source": {"content": "name: sales"}},
}


class PlatformHandler(BaseHTTPRequestHandler):
    def do_POST(self):
        assert self.path == "/api/mcp"
        assert self.headers["Authorization"] == "Bearer fixture-only"
        rpc = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        method = rpc["method"]
        if method == "notifications/initialized":
            self.send_response(202)
            self.end_headers()
            return
        if method == "initialize":
            result = {"protocolVersion": rpc["params"]["protocolVersion"], "capabilities": {"tools": {}},
                      "serverInfo": {"name": "fixture", "version": "1"}}
        elif method == "tools/list":
            result = {"tools": [{"name": name, "description": name, "inputSchema": {"type": "object"}}
                                for name in [*PLATFORM_RESULTS, "list_query_environments"]]}
        else:
            assert method == "tools/call"
            name, args = rpc["params"]["name"], rpc["params"]["arguments"]
            if name == "list_query_environments":
                data = {"items": [{"environmentId": ENVIRONMENT, "state": "READY", "activeBuildId": BUILD}]}
            else:
                assert args["environmentId"] == ENVIRONMENT
                if name not in ("search_assets", "search_metrics") or "cursor" in args:
                    assert args["expectedBuildId"] == BUILD
                data = dict(PLATFORM_RESULTS[name], scope={"environmentId": ENVIRONMENT, "buildId": BUILD})
                if "cursor" in args:
                    assert args["cursor"] == "upstream-page-2"
                    data.update(items=[], nextCursor=None)
            result = {"structuredContent": data, "content": [{"type": "text", "text": json.dumps(data)}]}
        payload = json.dumps({"jsonrpc": "2.0", "id": rpc["id"], "result": result}).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)

    def log_message(self, *_):
        pass


class DataToolTest(BackendTest):
    def session(self):
        return "/" + api(self.port, "", {})["id"] + "/turns"

    def call(self, session, tool, args):
        turn = api(self.port, session, {"requestId": str(uuid4()), "question": "tool-fixture " + json.dumps([tool, args])})
        self.assertEqual([tool], [entry["name"] for entry in turn["tools"]])
        return json.loads(turn["tools"][0]["result"])

    def test_data_tools(self):
        def git(*args):
            return subprocess.check_output(["git", *args], cwd=self.workdir, text=True, encoding="utf-8").strip()

        git("init", "-q", "-b", "main", "seed")
        git("-C", "seed", "-c", "user.name=Fixture", "-c", "user.email=fixture@localhost",
            "commit", "--allow-empty", "-qm", "initial")
        git("-C", "seed", "branch", "chat-modeling")
        git("clone", "-q", "--bare", "seed", "models.git")
        parent = git("-C", "models.git", "rev-parse", "main")
        platform = ThreadingHTTPServer(("127.0.0.1", 0), PlatformHandler)
        self.addCleanup(platform.server_close)
        threading.Thread(target=platform.serve_forever, daemon=True).start()
        self.addCleanup(platform.shutdown)
        self.env.update(CHAT_GIT_REPOSITORY=str(self.workdir / "models.git"), CHAT_GIT_BRANCH="chat-modeling",
                        CHAT_GIT_CACHE=str(self.workdir / "objects"), CHAT_PLATFORM_ENVIRONMENT_ID=ENVIRONMENT,
                        CHAT_PLATFORM_TOKEN="fixture-only", CHAT_PLATFORM_URL=f"http://127.0.0.1:{platform.server_port}")
        process = self.start_backend()
        first, second = self.session(), self.session()
        self.assertEqual("added", self.call(first, "memory", {"action": "add", "content": "使用公制"})["operation"])
        self.assertEqual("updated", self.call(second, "memory", {"action": "edit", "old_string": "公制",
                                                                  "new_string": "米制"})["operation"])
        self.assertEqual(parent, self.call(first, "list_directory", {})["commitSha"])
        change = {"op": "create", "path": "models/orders.yml", "content": "version: 2"}
        edit = lambda sha, changes: self.call(first, "edit_model_files", {"expectedSha": sha, "changes": changes})
        self.assertIn("仅允许", edit(parent, [change, dict(change, path="../invalid.yml")]))
        self.assertIn("YAML", edit(parent, [dict(change, content="[")]))
        self.assertEqual(parent, git("-C", "models.git", "rev-parse", "chat-modeling"))
        created = edit(parent, [change])["commitSha"]
        self.assertEqual(created, git("-C", "models.git", "rev-parse", "chat-modeling"))
        self.assertIn("分支已变化", edit(parent, [change]))
        self.assertEqual("version: 2", self.call(second, "read_file", {"path": change["path"]})["content"])
        changed = edit(created, [{"op": "replace", "path": change["path"], "oldText": "2", "newText": "3"}])
        self.assertEqual("version: 3", git("-C", "models.git", "show", changed["commitSha"] + ":" + change["path"]))
        self.assertEqual(parent, git("-C", "models.git", "rev-parse", "main"))
        self.assertEqual("version: 2", self.call(first, "read_file", {"path": change["path"], "commitSha": created})["content"])

        guided = api(self.port, first, {"requestId": str(uuid4()), "question": ASSET_QUESTION})
        self.assertEqual(["read_skill", "search_assets"], [step["name"] for step in guided["tools"]])
        self.assertEqual({"skill_name": "asset-discovery"}, json.loads(guided["tools"][0]["arguments"]))
        self.assertEqual([{"name": "sales"}], json.loads(guided["tools"][1]["result"])["items"])

        filters = {"access": "QUERYABLE", "assetTypes": ["METRIC"]}
        assets = self.call(first, "search_assets", filters)
        self.assertEqual([{"name": "sales"}], assets["items"])
        self.assertNotEqual("upstream-page-2", assets["nextCursor"])
        page = dict(filters, cursor=assets["nextCursor"])
        self.assertEqual([], self.call(first, "search_assets", page)["items"])
        self.assertIn("游标已失效", self.call(second, "search_assets", page))
        for name, args in [("search_metrics", {"keyword": "sales"}), ("get_metric_definition", {"resourceId": METRIC}),
                           ("list_metric_dimensions", {"metrics": ["sales"]}), ("read_resource_source", {"resourceId": METRIC})]:
            self.assertEqual(PLATFORM_RESULTS[name], self.call(second, name, args))

        self.stop(process)
        self.start_backend()
        self.assertEqual("使用米制", self.call(first, "memory", {"action": "read"})["content"])


if __name__ == "__main__":
    unittest.main()
