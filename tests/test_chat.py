"""运行已打包的后端，使用独立 PostgreSQL 实例与本地模型协议替身。"""
import json
import os
from pathlib import Path
import secrets
import socket
import struct
import subprocess
import tempfile
import threading
import time
import unittest
from concurrent.futures import ThreadPoolExecutor
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.error import HTTPError, URLError
from urllib.request import Request, urlopen
from uuid import uuid4

ROOT = Path(__file__).resolve().parents[1]
JAR = ROOT / "backend/app/target/react-agent-chat-0.1.0.jar"
SECRET = "云杉-" + secrets.token_hex(4)
FIRST_DELTA_READ = threading.Event()
CLIENT_DISCONNECTED = threading.Event()
TOOL_REQUESTS = {
    "东京时间": ("current_time", {"zone": "Asia/Tokyo"}, "Asia/Tokyo"),
    "计算小数": ("calculate", {"operation": "ADD", "left": 0.1, "right": 0.2}, r"^0\.3$"),
    "除以零": ("calculate", {"operation": "DIVIDE", "left": 3, "right": 0}, "除数不能为零"),
    "时区换算": ("convert_time_zone", {"dateTime": "2026-12-02T23:30:00-05:00", "targetZone": "Asia/Tokyo"},
                 r'^"2026-12-03T13:30:00\+09:00\[Asia/Tokyo\]"$'),
    "日期差": ("days_between", {"startDate": "2024-02-28", "endDate": "2024-03-01"}, "^2$"),
    "核对模型分支的步骤": ("read_skill", {"skill_name": "dbt-modeling"}, "git_search"),
    "回顾偏好的步骤": ("read_skill", {"skill_name": "session-summarize"}, "只有“长期记忆候选”进入清单"),
    "区分存储归属的步骤": ("read_skill", {"skill_name": "storage-classify"}, "把混合表述拆成独立条目"),
    "整理偏好的步骤": ("read_skill", {"skill_name": "memory-organization"}, "比较偏好时先核对作用范围"),
    "整理会议": ("read_skill", {"skill_name": "meeting-notes"}, "决定事项"),
}


class ModelHandler(BaseHTTPRequestHandler):
    """仅在测试中生成模型决定，工具结果必须来自真实的 Agent 工具节点。"""

    def next_tool(self, messages):
        last = messages[-1]
        if last["role"] == "user":
            if last["content"] in TOOL_REQUESTS:
                return TOOL_REQUESTS[last["content"]][:2]
            if last["content"].startswith("tool-fixture "):
                return json.loads(last["content"].removeprefix("tool-fixture "))

    def do_POST(self):
        if self.headers.get("Transfer-Encoding", "").lower() == "chunked":
            chunks = []
            while (size := int(self.rfile.readline().split(b";")[0], 16)):
                chunks.append(self.rfile.read(size))
                self.rfile.readline()
            self.rfile.readline()
            body = json.loads(b"".join(chunks))
        else:
            body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        messages = body["messages"]
        # 模拟上游对工具调用与回执配对的校验，拒绝中断后直接追加用户消息。
        pending = set()
        for message in messages:
            if pending:
                response_id = message.get("tool_call_id")
                if message["role"] != "tool" or response_id not in pending:
                    self.send_error(400, "unanswered tool call")
                    return
                pending.remove(response_id)
            if message["role"] == "assistant":
                pending.update(call["id"] for call in message.get("tool_calls", []))
        if pending:
            self.send_error(400, "unanswered tool call")
            return
        if hasattr(self.server, "requests"):
            self.server.requests.append(body)
        last = messages[-1]
        if (getattr(self.server, "fail_after_memory_save", False) and last["role"] == "tool"
                and any(call["id"] == last.get("tool_call_id") and call["function"]["name"] == "saveMemory"
                        for message in messages for call in message.get("tool_calls", []))):
            self.send_error(400, "model failure after memory save")
            return
        reply = {"role": "assistant"}
        reason = "stop"
        tool_request = self.next_tool(messages)
        if tool_request:
            name, arguments = tool_request
            tools = [tool["function"]["name"] for tool in body["tools"]]
            assert len(tools) == len(set(tools)), tools
            assert name in tools, tools
            if name in ("git_list", "git_search", "git_read"):
                definition = next(t["function"] for t in body["tools"] if t["function"]["name"] == name)
                assert {"repository", "branch"} <= set(definition["parameters"]["required"])
            if name == "git_branches":
                definition = next(t["function"] for t in body["tools"] if t["function"]["name"] == name)
                assert set(definition["parameters"]["required"]) == {"repository"}
            if name == "read_skill":
                catalog = "\n".join(message["content"] for message in messages if message["role"] == "system")
                assert arguments["skill_name"] in catalog
                assert "只有“长期记忆候选”进入清单" not in catalog
            reason = "tool_calls"
            reply["tool_calls"] = [{"id": "call_" + uuid4().hex, "type": "function",
                                    "function": {"name": name, "arguments": json.dumps(arguments)}}]
        elif not body.get("tools") and hasattr(self.server, "requests"):
            if self.server.fail_summary:
                self.send_error(400, "summary unavailable")
                return
            reply["content"] = "摘要：" + (SECRET if SECRET in last["content"] else "无代号")
        elif last["content"] == "故障":
            self.send_error(400, "model failure")
            return
        elif last["content"] == "代号是什么":
            reply["content"] = SECRET if any(SECRET in str(m["content"]) for m in messages[:-1]) else "未知"
        elif last["role"] == "tool":
            reply["content"] = last["content"]
        else:
            reply["content"] = "收到"
        if body.get("stream"):
            self.send_response(200)
            self.send_header("Content-Type", "text/event-stream")
            self.end_headers()

            def chunk(delta, finish=None):
                event = {"id": "test", "object": "chat.completion.chunk", "model": "test",
                         "choices": [{"index": 0, "delta": delta, "finish_reason": finish}]}
                self.wfile.write(("data: " + json.dumps(event) + "\n\n").encode())
                self.wfile.flush()

            # 后半段等客户端收到第一段后再生成，整轮缓冲会触发超时。
            if "tool_calls" in reply:
                reply["tool_calls"][0]["index"] = 0
                chunk(reply)
            else:
                content = reply["content"]
                chunk({"role": "assistant", "content": content[:1]})
                if last["content"] == "中途断流":
                    chunk({"content": "一半"})
                    return
                if last["content"] in ("流式验证", "客户端断开"):
                    # 1.1.x OpenAI 适配器留一个分片用于合并 usage，先送出第二段。
                    chunk({"content": "到"})
                    ready = FIRST_DELTA_READ if last["content"] == "流式验证" else CLIENT_DISCONNECTED
                    assert ready.wait(8), "首个文本分片被缓冲"
                    chunk({"content": "。"})
                else:
                    chunk({"content": content[1:]})
            chunk({}, reason)
            self.wfile.write(b"data: [DONE]\n\n")
            return
        response = json.dumps({"id": "test", "object": "chat.completion", "model": "test",
                               "choices": [{"index": 0, "message": reply, "finish_reason": reason}],
                               "usage": {"prompt_tokens": 1, "completion_tokens": 1, "total_tokens": 2}}).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(response)))
        self.end_headers()
        self.wfile.write(response)

    def log_message(self, *_):
        pass


def api(port, path, payload=None):
    data = None if payload is None else json.dumps(payload).encode()
    request = Request(f"http://127.0.0.1:{port}/api/sessions{path}", data=data,
                      headers={"Content-Type": "application/json"})
    with urlopen(request, timeout=45) as response:
        return json.load(response)


class BackendTest(unittest.TestCase):
    model_handler = ModelHandler

    def stream_events(self, path, question, token=None):
        payload = {"requestId": token or str(uuid4()), "question": question}
        req = Request(f"http://127.0.0.1:{self.port}/api/sessions{path}/stream",
                      data=json.dumps(payload).encode(),
                      headers={"Content-Type": "application/json", "Accept": "text/event-stream"})
        with urlopen(req, timeout=20) as response:
            self.assertEqual("text/event-stream", response.headers.get_content_type())
            self.assertEqual("utf-8", response.headers.get_content_charset())
            self.assertEqual("no-store", response.headers["Cache-Control"])
            self.assertEqual("no", response.headers["X-Accel-Buffering"])
            event_type, data = None, []
            for line in response:
                line = line.decode("utf-8").rstrip("\r\n")
                if line.startswith("event:"):
                    event_type = line.removeprefix("event:").strip()
                elif line.startswith("data:"):
                    data.append(line.removeprefix("data:").removeprefix(" "))
                elif not line and data:
                    yield {"type": event_type, "data": json.loads("\n".join(data))}
                    event_type, data = None, []

    def start_backend(self):
        process = subprocess.Popen(["java", "-jar", str(JAR)], cwd=self.workdir, env=self.env)
        self.addCleanup(self.stop, process)
        for _ in range(120):
            if process.poll() is not None:
                self.fail("后端提前退出，请检查上方启动日志")
            try:
                api(self.port, "")
                return process
            except (URLError, TimeoutError):
                time.sleep(0.5)
        self.fail("后端启动超时")

    @staticmethod
    def stop(process):
        if process.poll() is None:
            process.terminate()
            process.wait(timeout=15)

    def setUp(self):
        self.assertTrue(JAR.exists(), "请先构建可运行的后端 JAR")
        work_dir = tempfile.TemporaryDirectory(prefix="react-chat-test-")
        self.addCleanup(work_dir.cleanup)
        self.workdir = Path(work_dir.name)
        (self.workdir / "application.properties").write_text(
            "chat.model.name=test\nchat.model.base-url=${CHAT_MODEL_BASE_URL}\n", encoding="utf-8")
        postgres = f"react-chat-test-{uuid4().hex}"
        self.postgres = postgres
        password = secrets.token_hex(16)
        container = subprocess.run(["docker", "run", "--rm", "--detach", "--name", postgres,
                                    "-e", "POSTGRES_DB=react_chat", "-e", "POSTGRES_USER=react_chat",
                                    "-e", "POSTGRES_PASSWORD", "-p", "127.0.0.1::5432", "postgres:16-alpine"],
                                   env=dict(os.environ, POSTGRES_PASSWORD=password),
                                   capture_output=True, text=True)
        self.assertEqual(0, container.returncode, container.stderr)
        self.addCleanup(subprocess.run, ["docker", "rm", "-f", postgres], capture_output=True)
        deadline = time.monotonic() + 30
        while subprocess.run(["docker", "exec", postgres, "pg_isready", "-h", "127.0.0.1",
                              "-U", "react_chat", "-d", "react_chat"], capture_output=True).returncode:
            if time.monotonic() >= deadline:
                self.fail("测试用 PostgreSQL 启动超时")
            time.sleep(0.25)
        address = subprocess.check_output(["docker", "port", postgres, "5432/tcp"], text=True).strip()
        self.model = model = ThreadingHTTPServer(("127.0.0.1", 0), self.model_handler)
        self.addCleanup(model.server_close)
        threading.Thread(target=model.serve_forever, daemon=True).start()
        self.addCleanup(model.shutdown)
        with socket.socket() as listener:
            listener.bind(("127.0.0.1", 0))
            self.port = listener.getsockname()[1]
        env = {key: value for key, value in os.environ.items()
               if not key.startswith(("CHAT_DB_", "SPRING_DATASOURCE_"))}
        self.env = dict(env, CHAT_SKILLS_DIR=str(ROOT / "skills"), CHAT_MODEL_API_KEY="test",
                        CHAT_DB_URL=f"jdbc:postgresql://{address}/react_chat", CHAT_DB_USER="react_chat",
                        CHAT_DB_PASSWORD=password,
                        CHAT_MODEL_BASE_URL=f"http://127.0.0.1:{model.server_port}", SERVER_PORT=str(self.port),
                        SERVER_TOMCAT_THREADS_MAX="1", SERVER_TOMCAT_THREADS_MIN_SPARE="1")

    def sql(self, statement):
        result = subprocess.run(["docker", "exec", self.postgres, "psql", "-U", "react_chat", "-d", "react_chat",
                                 "-v", "ON_ERROR_STOP=1", "-At", "-c", statement], capture_output=True)
        self.assertEqual(0, result.returncode, result.stderr.decode("utf-8"))
        return result.stdout.decode("utf-8").strip()


class ChatTest(BackendTest):
    def test_postgres_saver_persists_nodes_and_migrates_legacy_checkpoint(self):
        with (self.workdir / "application.properties").open("a", encoding="utf-8") as config:
            config.write("spring.datasource.hikari.maximum-pool-size=1\n"
                         "spring.datasource.hikari.connection-timeout=1000\n")
        process = self.start_backend()
        session = api(self.port, "", {})["id"]
        path = "/" + session + "/turns"
        self.assertEqual("1", self.sql("SELECT count(*) FROM information_schema.columns "
                                      "WHERE table_schema = current_schema() AND table_name = 'graphcheckpoint' "
                                      "AND column_name = 'checkpoint_seq'"))
        checkpoints = ("SELECT count(*) FROM GraphCheckpoint c JOIN GraphThread t USING (thread_id) "
                       f"WHERE t.thread_name = '{session}' AND NOT t.is_released")
        first_delta = threading.Event()
        FIRST_DELTA_READ.clear()

        def consume():
            events = []
            for event in self.stream_events(path, "流式验证"):
                events.append(event)
                if event["type"] == "delta":
                    first_delta.set()
            return events

        with ThreadPoolExecutor(max_workers=1) as executor:
            pending = executor.submit(consume)
            try:
                self.assertTrue(first_delta.wait(8), "模型没有开始流式回复")
                # 本轮尚未完成，框架节点检查点已经在独立事务中落库。
                self.assertGreater(int(self.sql(checkpoints)), 0)
                self.assertEqual("0", self.sql(f"SELECT count(*) FROM chat_turn WHERE session_id = '{session}'"))
            finally:
                FIRST_DELTA_READ.set()
            self.assertEqual("done", pending.result(timeout=15)[-1]["type"])

        before_failure = int(self.sql(checkpoints))
        self.assertGreater(before_failure, 1)
        with self.assertRaises(HTTPError) as failure:
            api(self.port, path, {"requestId": str(uuid4()), "question": "故障"})
        self.assertEqual(502, failure.exception.code)
        failure.exception.close()
        self.assertGreater(int(self.sql(checkpoints)), before_failure)
        self.assertEqual(1, len(api(self.port, path)))
        api(self.port, path, {"requestId": str(uuid4()), "question": SECRET})
        self.stop(process)
        # 模拟 1.1.x 已有非空检查点表，验证新版能补齐序列列并保留历史顺序。
        self.sql("ALTER TABLE GraphCheckpoint DROP COLUMN checkpoint_seq CASCADE")
        process = self.start_backend()
        self.assertEqual(SECRET, api(self.port, path, {"requestId": str(uuid4()), "question": "代号是什么"})["answer"])

        # 将同一份框架状态放回旧表，验证升级时能恢复已有会话。
        self.stop(process)
        self.sql(f"""
            UPDATE chat_session s SET checkpoint_id = c.checkpoint_id::text,
                node_id = c.node_id, next_node_id = c.next_node_id,
                state_data = decode(c.state_data->>'binaryPayload', 'base64')
            FROM GraphCheckpoint c JOIN GraphThread t USING (thread_id)
            WHERE s.id = '{session}' AND t.thread_name = s.id::text
                AND c.checkpoint_id = (SELECT checkpoint_id FROM GraphCheckpoint
                    WHERE thread_id = t.thread_id ORDER BY saved_at DESC LIMIT 1);
            DELETE FROM GraphThread WHERE thread_name = '{session}';
        """)
        self.assertEqual("0", self.sql(checkpoints))
        self.start_backend()
        self.assertEqual("1", self.sql(checkpoints))
        self.assertEqual("application/json", self.sql("SELECT DISTINCT state_content_type FROM GraphCheckpoint"))
        self.assertEqual(SECRET, api(self.port, path, {"requestId": str(uuid4()), "question": "代号是什么"})["answer"])

    def test_restart_with_unanswered_tool_call_accepts_next_question(self):
        process = self.start_backend()
        session = api(self.port, "", {})["id"]
        path = "/" + session + "/turns"
        self.assertEqual("0.3", api(self.port, path, {"requestId": str(uuid4()), "question": "计算小数"})["answer"])
        self.stop(process)
        # 回到模型已提交工具调用、工具回执尚未保存的节点，模拟该时刻 JVM 中断。
        pending = ("SELECT c.checkpoint_id FROM GraphCheckpoint c JOIN GraphThread t USING (thread_id) "
                   f"WHERE t.thread_name = '{session}' AND c.next_node_id ILIKE '%tool%' "
                   "ORDER BY c.saved_at DESC LIMIT 1")
        checkpoint = self.sql(pending)
        self.assertTrue(checkpoint, "没有找到工具执行前的模型检查点")
        self.sql(f"""DELETE FROM GraphCheckpoint WHERE thread_id =
            (SELECT thread_id FROM GraphThread WHERE thread_name = '{session}')
            AND saved_at > (SELECT saved_at FROM GraphCheckpoint WHERE checkpoint_id = '{checkpoint}')""")
        self.start_backend()
        turn = api(self.port, path, {"requestId": str(uuid4()), "question": "继续"})
        self.assertEqual("收到", turn["answer"])
        self.assertEqual([], turn["tools"])

    def test_imports_1_1_2_2_checkpoint_with_tool_history(self):
        self.model.requests = []
        self.model.fail_summary = False
        process = self.start_backend()
        session = api(self.port, "", {})["id"]
        self.stop(process)
        # 固定样本由真实 1.1.2.2 的 DEFAULT_JACKSON_SERIALIZER 生成，包含完整工具往返。
        encoded = (ROOT / "tests/fixtures/checkpoint-1.1.2.2.b64").read_text(encoding="utf-8").strip()
        self.sql(f"""UPDATE chat_session SET checkpoint_id = '{uuid4()}', node_id = 'legacy_model',
            next_node_id = '__END__', state_data = decode('{encoded}', 'base64') WHERE id = '{session}'""")
        self.start_backend()
        turn = api(self.port, "/" + session + "/turns", {"requestId": str(uuid4()), "question": "继续"})
        self.assertEqual("收到", turn["answer"])
        self.assertEqual([], turn["tools"])
        prompt = self.model.requests[-1]["messages"]
        self.assertTrue(any(m["role"] == "user" and m["content"] == "legacy-checkpoint-1.1.2.2" for m in prompt))
        tool = next(m for m in prompt if m["role"] == "tool")
        self.assertEqual("legacy-tool-call", tool["tool_call_id"])
        self.assertEqual("0.3", tool["content"])
        assistant = next(m for m in prompt if m.get("tool_calls"))
        self.assertEqual("legacy-tool-call", assistant["tool_calls"][0]["id"])

    def test_budget_rejection_does_not_persist_question(self):
        with (self.workdir / "application.properties").open("a", encoding="utf-8") as config:
            config.write("chat.context.window=8192\nchat.context.compression-threshold=2048\n"
                         "chat.context.max-output-tokens=1024\nchat.context.summary-max-tokens=128\n")
        self.start_backend()
        session = api(self.port, "", {})["id"]
        path = "/" + session + "/turns"
        with self.assertRaises(HTTPError) as failure:
            api(self.port, path, {"requestId": str(uuid4()), "question": "word " * 3000})
        self.assertEqual(502, failure.exception.code)
        failure.exception.close()
        self.assertEqual("0", self.sql("SELECT count(*) FROM GraphCheckpoint"))
        self.assertEqual("收到", api(self.port, path, {"requestId": str(uuid4()), "question": "继续"})["answer"])

    def test_configured_budget_compacts_history_and_keeps_tool_calls(self):
        (self.workdir / "application.properties").write_text(
            "chat.model.name=test/budget-model\n"
            "chat.model.base-url=${CHAT_MODEL_BASE_URL}\n"
            "chat.context.window=8192\n"
            "chat.context.compression-threshold=2048\n"
            "chat.context.max-output-tokens=1024\n"
            "chat.context.summary-max-tokens=128\n", encoding="utf-8")
        with (self.workdir / "application.properties").open("a", encoding="utf-8") as config:
            config.write("chat.context.max-messages=2\n")
        self.model.requests = []
        self.model.fail_summary = True
        process = self.start_backend()
        path = "/" + api(self.port, "", {})["id"] + "/turns"
        first = SECRET + " " + secrets.token_hex(450)
        api(self.port, path, {"requestId": str(uuid4()), "question": first})
        self.assertEqual(1, len(self.model.requests))
        self.assertEqual("test/budget-model", self.model.requests[0]["model"])
        self.assertEqual(1024, self.model.requests[0]["max_tokens"])
        for _ in range(8):
            payload = {"requestId": str(uuid4()), "question": secrets.token_hex(450)}
            try:
                api(self.port, path, payload)
            except HTTPError as error:
                self.assertEqual(502, error.code)
                error.close()
                break
        else:
            self.fail("长会话没有触发摘要")
        self.assertNotIn(payload["question"], [turn["question"] for turn in api(self.port, path)])
        self.model.fail_summary = False
        api(self.port, path, payload)
        summaries = [req for req in self.model.requests if not req.get("tools")]
        self.assertTrue(any(SECRET in req["messages"][-1]["content"] for req in summaries))
        self.assertTrue(all(req["max_tokens"] == 128 for req in summaries))
        self.stop(process)
        self.start_backend()
        events = list(self.stream_events(path, "计算小数"))
        self.assertEqual(["tool", "done"], [e["type"] for e in events if e["type"] != "delta"])
        prompt = self.model.requests[-1]["messages"]
        self.assertEqual("tool", prompt[-1]["role"])
        self.assertEqual(prompt[-2]["tool_calls"][0]["id"], prompt[-1]["tool_call_id"])
        self.assertFalse(any(first in (m["content"] or "") for m in prompt if "content" in m))
        self.assertTrue(any(m["role"] == "user" and (m.get("content") or "").startswith("历史对话摘要（供参考）")
                            for m in prompt), "消息过滤器丢失了摘要")
        self.assertEqual(SECRET, api(self.port, path, {"requestId": str(uuid4()), "question": "代号是什么"})["answer"])
        self.assertEqual(first, api(self.port, path)[0]["question"])

    def test_chat_survives_restart_and_dispatches_tools(self):
        process = self.start_backend()
        first = "/" + api(self.port, "", {})["id"] + "/turns"
        second = "/" + api(self.port, "", {})["id"] + "/turns"

        def stream(path, question, token=None):
            events = []
            for event in self.stream_events(path, question, token):
                events.append(event)
                if question == "流式验证" and event["type"] == "delta" and not FIRST_DELTA_READ.is_set():
                    # 唯一的 Servlet 线程应能读历史，此时模型仍在等客户端继续。
                    self.assertEqual([], api(self.port, path))
                    with self.assertRaises(HTTPError) as concurrent:
                        stream(path, "同一会话的并发请求")
                    self.assertEqual(409, concurrent.exception.code)
                    concurrent.exception.close()
                    FIRST_DELTA_READ.set()
            return events

        # 分片和工具结果均走真实 HTTP 流，每次工具调用只推送一条最终记录。
        stream_session = api(self.port, "", {})
        self.assertEqual("新对话", stream_session["title"])
        stream_path = "/" + stream_session["id"] + "/turns"
        FIRST_DELTA_READ.clear()
        events = stream(stream_path, "流式验证")
        self.assertEqual(["收", "到", "。"], [e["data"] for e in events if e["type"] == "delta"])
        self.assertEqual("done", events[-1]["type"])
        self.assertEqual("流式验证", api(self.port, "")[0]["title"])
        for question, (name, arguments, expected) in TOOL_REQUESTS.items():
            request_id = str(uuid4())
            events = stream(stream_path, question, request_id)
            tool_events = [e for e in events if e["type"] == "tool"]
            self.assertEqual(1, len(tool_events))
            finish = tool_events[0]
            self.assertEqual("success", finish["data"]["status"])
            self.assertEqual(name, finish["data"]["name"])
            self.assertTrue(finish["data"]["id"])
            self.assertEqual(arguments, json.loads(finish["data"]["arguments"]))
            self.assertRegex(finish["data"]["result"], expected)
            first_delta = next(e for e in events if e["type"] == "delta")
            self.assertLess(events.index(finish), events.index(first_delta))
            self.assertEqual("done", events[-1]["type"])
            self.assertEqual([finish["data"]], events[-1]["data"]["tools"])
            self.assertEqual([events[-1]], stream(stream_path, question, request_id))
            self.assertEqual(events[-1]["data"], api(self.port, stream_path)[-1])
        self.assertEqual("流式验证", api(self.port, "")[0]["title"])

        # 上游异常断开时，前端应收到中止事件，数据库不能留下伪造的完整轮次。
        failed = stream(stream_path, "中途断流")
        self.assertIn("delta", [e["type"] for e in failed])
        self.assertEqual("error", failed[-1]["type"])
        self.assertEqual(1 + len(TOOL_REQUESTS), len(api(self.port, stream_path)))
        with self.assertRaises(HTTPError) as unknown:
            stream("/" + str(uuid4()) + "/turns", "不存在的会话")
        self.assertEqual(404, unknown.exception.code)
        unknown.exception.close()
        with self.assertRaises(HTTPError) as unavailable:
            stream(stream_path, "故障")
        self.assertEqual(502, unavailable.exception.code)
        self.assertEqual("text/event-stream", unavailable.exception.headers.get_content_type())
        self.assertIn(b"event:error", unavailable.exception.read())
        unavailable.exception.close()

        # 前端读到首段后主动重置 TCP 连接，上游模型随后继续发送剩余内容。
        disconnected_path = "/" + api(self.port, "", {})["id"] + "/turns"
        request_id = str(uuid4())
        question = "客户端断开"
        payload = json.dumps({"requestId": request_id, "question": question}).encode()
        CLIENT_DISCONNECTED.clear()
        with socket.create_connection(("127.0.0.1", self.port), timeout=8) as connection:
            connection.sendall((
                f"POST /api/sessions{disconnected_path}/stream HTTP/1.1\r\n"
                f"Host: 127.0.0.1:{self.port}\r\nAccept: text/event-stream\r\n"
                f"Content-Type: application/json\r\nContent-Length: {len(payload)}\r\n\r\n"
            ).encode() + payload)
            received = bytearray()
            while b"event:delta" not in received:
                block = connection.recv(4096)
                self.assertTrue(block, "连接在收到首个 delta 之前关闭")
                received.extend(block)
            linger_format = "HH" if os.name == "nt" else "ii"
            connection.setsockopt(socket.SOL_SOCKET, socket.SO_LINGER, struct.pack(linger_format, 1, 0))
        CLIENT_DISCONNECTED.set()

        # 即使流已关闭，成功轮次仍须写入数据库，相同请求标识可以取回最终结果。
        deadline = time.monotonic() + 6
        while not (saved := api(self.port, disconnected_path)) and time.monotonic() < deadline:
            time.sleep(0.1)
        self.assertEqual([{"question": question, "answer": "收到。", "tools": []}], saved)
        self.assertEqual([{"type": "done", "data": saved[0]}], stream(disconnected_path, question, request_id))

        def send(path, question, token=None):
            return api(self.port, path, {"requestId": token or str(uuid4()), "question": question})["answer"]

        # 工具往返、技能正文及幂等重试均通过公开 HTTP 接口验证。
        token = str(uuid4())
        self.assertEqual(send(first, SECRET, token), send(first, SECRET, token))
        self.assertEqual(1, len(api(self.port, first)))
        self.assertIn("Asia/Tokyo", send(first, "东京时间"))
        self.assertIn("不得把建议写成决定", send(first, "整理会议"))
        with self.assertRaises(HTTPError) as failure:
            send(first, "故障")
        self.assertEqual(502, failure.exception.code)
        failure.exception.close()
        self.assertEqual(3, len(api(self.port, first)))

        # 重新启动 JVM，模型只能从恢复的检查点中获知上次会话的代号。
        self.stop(process)
        self.start_backend()
        self.assertEqual(saved, api(self.port, disconnected_path))
        self.assertEqual("read_skill", api(self.port, stream_path)[-1]["tools"][0]["name"])
        self.assertEqual(SECRET, send(first, "代号是什么"))
        self.assertEqual("未知", send(second, "代号是什么"))
        self.assertEqual([SECRET, "东京时间", "整理会议", "代号是什么"],
                         [turn["question"] for turn in api(self.port, first)])


if __name__ == "__main__":
    unittest.main()
