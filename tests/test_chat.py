"""运行已打包的后端，使用临时 H2 文件与本地模型协议替身。"""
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
    "查资产清单的步骤": ("read_skill", {"skill_name": "asset-discovery"}, "选择搜索范围"),
    "核对模型分支的步骤": ("read_skill", {"skill_name": "dbt-modeling"}, "oldText 必须逐字且唯一"),
    "回顾偏好的步骤": ("read_skill", {"skill_name": "session-summarize"}, "只有“长期记忆候选”进入清单"),
    "区分存储归属的步骤": ("read_skill", {"skill_name": "storage-classify"}, "把混合表述拆成独立条目"),
    "整理偏好的步骤": ("read_skill", {"skill_name": "memory-organization"}, "比较偏好时先核对作用范围"),
    "整理会议": ("read_skill", {"skill_name": "meeting-notes"}, "决定事项"),
}


ASSET_QUESTION = "请列出当前账号可查的指标。"


class ModelHandler(BaseHTTPRequestHandler):
    """仅在测试中生成模型决定，工具结果必须来自真实的 Agent 工具节点。"""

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
        last = messages[-1]
        reply = {"role": "assistant"}
        reason = "stop"
        tool_request = None
        if last["role"] == "user" and last["content"] == ASSET_QUESTION:
            tool_request = ("read_skill", {"skill_name": "asset-discovery"})
        elif last["role"] == "tool":
            question = next(message["content"] for message in reversed(messages) if message["role"] == "user")
            if question == ASSET_QUESTION and "选择搜索范围" in last["content"]:
                tool_request = ("search_assets", {"assetTypes": ["METRIC"], "access": "QUERYABLE"})
            else:
                reply["content"] = last["content"]
        elif last["content"] in TOOL_REQUESTS:
            tool_request = TOOL_REQUESTS[last["content"]][:2]
        elif last["content"].startswith("tool-fixture "):
            tool_request = json.loads(last["content"].removeprefix("tool-fixture "))
        if tool_request:
            name, arguments = tool_request
            tools = [tool["function"]["name"] for tool in body["tools"]]
            assert name in tools, tools
            if name == "read_skill":
                catalog = "\n".join(message["content"] for message in messages if message["role"] == "system")
                assert arguments["skill_name"] in catalog
                assert "oldText 必须逐字且唯一" not in catalog
            reason = "tool_calls"
            reply["tool_calls"] = [{"id": "call_" + uuid4().hex, "type": "function",
                                    "function": {"name": name, "arguments": json.dumps(arguments)}}]
        elif last["content"] == "故障":
            self.send_error(400, "model failure")
            return
        elif last["content"] == "代号是什么":
            reply["content"] = SECRET if any(SECRET in str(m["content"]) for m in messages[:-1]) else "未知"
        elif last["role"] != "tool":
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
        # 以临时目录作为工作目录，验证真实默认配置能创建并重新打开 H2 文件。
        database_dir = tempfile.TemporaryDirectory(prefix="react-chat-h2-")
        self.addCleanup(database_dir.cleanup)
        self.workdir = Path(database_dir.name)
        model = ThreadingHTTPServer(("127.0.0.1", 0), ModelHandler)
        self.addCleanup(model.server_close)
        threading.Thread(target=model.serve_forever, daemon=True).start()
        self.addCleanup(model.shutdown)
        with socket.socket() as listener:
            listener.bind(("127.0.0.1", 0))
            self.port = listener.getsockname()[1]
        env = {key: value for key, value in os.environ.items()
               if not key.startswith(("CHAT_DB_", "SPRING_DATASOURCE_"))}
        self.env = dict(env, CHAT_SKILLS_DIR=str(ROOT / "skills"), CHAT_MODEL_API_KEY="test",
                        CHAT_MODEL_BASE_URL=f"http://127.0.0.1:{model.server_port}", SERVER_PORT=str(self.port),
                        SERVER_TOMCAT_THREADS_MAX="1", SERVER_TOMCAT_THREADS_MIN_SPARE="1")


class ChatTest(BackendTest):
    def test_chat_survives_restart_and_dispatches_tools(self):
        process = self.start_backend()
        first = "/" + api(self.port, "", {})["id"] + "/turns"
        second = "/" + api(self.port, "", {})["id"] + "/turns"

        def stream(path, question, token=None):
            payload = {"requestId": token or str(uuid4()), "question": question}
            req = Request(f"http://127.0.0.1:{self.port}/api/sessions{path}/stream",
                          data=json.dumps(payload).encode(),
                          headers={"Content-Type": "application/json", "Accept": "text/event-stream"})
            with urlopen(req, timeout=20) as response:
                self.assertEqual("text/event-stream", response.headers.get_content_type())
                self.assertEqual("utf-8", response.headers.get_content_charset())
                self.assertEqual("no-store", response.headers["Cache-Control"])
                self.assertEqual("no", response.headers["X-Accel-Buffering"])
                events = []
                event_type = None
                data = []
                for line in response:
                    line = line.decode("utf-8").rstrip("\r\n")
                    if line.startswith("event:"):
                        event_type = line.removeprefix("event:").strip()
                    elif line.startswith("data:"):
                        data.append(line.removeprefix("data:").removeprefix(" "))
                    elif not line and data:
                        events.append({"type": event_type, "data": json.loads("\n".join(data))})
                        if question == "流式验证" and event_type == "delta" and not FIRST_DELTA_READ.is_set():
                            # 唯一的 Servlet 线程应能读历史，此时模型仍在等客户端继续。
                            self.assertEqual([], api(self.port, path))
                            with self.assertRaises(HTTPError) as concurrent:
                                stream(path, "同一会话的并发请求")
                            self.assertEqual(409, concurrent.exception.code)
                            concurrent.exception.close()
                            FIRST_DELTA_READ.set()
                        event_type, data = None, []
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
        self.assertTrue((self.workdir / "data/react-chat.mv.db").is_file())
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
