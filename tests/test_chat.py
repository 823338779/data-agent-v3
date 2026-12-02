"""运行已打包的后端，使用独立 PostgreSQL 容器及本地模型协议替身。"""
import json
import os
from pathlib import Path
import secrets
import socket
import subprocess
import threading
import time
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.error import HTTPError, URLError
from urllib.request import Request, urlopen
from uuid import uuid4

ROOT = Path(__file__).resolve().parents[1]
JAR = ROOT / "backend/target/react-agent-chat-0.1.0.jar"
SECRET = "云杉-" + secrets.token_hex(4)
FIRST_DELTA_READ = threading.Event()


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
        if last["role"] == "tool":
            reply["content"] = last["content"]
        elif last["content"] in ("东京时间", "整理会议"):
            name, arguments = ("current_time", {"zone": "Asia/Tokyo"}) if last["content"] == "东京时间" else (
                "read_skill", {"skill_name": "meeting-notes"})
            tools = [tool["function"]["name"] for tool in body["tools"]]
            assert name in tools, tools
            if name == "read_skill":
                assert "meeting-notes" in str(messages[:-1])
            reason = "tool_calls"
            reply["tool_calls"] = [{"id": "call_" + uuid4().hex, "type": "function",
                                    "function": {"name": name, "arguments": json.dumps(arguments)}}]
        elif last["content"] == "故障":
            self.send_error(400, "model failure")
            return
        elif last["content"] == "代号是什么":
            reply["content"] = SECRET if any(SECRET in str(m["content"]) for m in messages[:-1]) else "未知"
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
                if last["content"] == "流式验证":
                    # 1.1.x OpenAI 适配器留一个分片用于合并 usage，先送出第二段。
                    chunk({"content": "到"})
                    assert FIRST_DELTA_READ.wait(8), "首个文本分片被缓冲"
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


class ChatTest(unittest.TestCase):
    def start_backend(self):
        process = subprocess.Popen(["java", "-jar", str(JAR)], env=self.env)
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

    def test_chat_survives_restart_and_dispatches_tools(self):
        self.assertTrue(JAR.exists(), "请先构建可运行的后端 JAR")
        # 每次验证创建独立容器与随机端口，清理动作只针对这次创建的容器。
        password = secrets.token_urlsafe(24)
        container = subprocess.check_output([
            "docker", "run", "-d", "--rm", "-p", "127.0.0.1::5432",
            "-e", f"POSTGRES_PASSWORD={password}", "postgres:16-alpine"], text=True).strip()
        self.addCleanup(subprocess.run, ["docker", "stop", container], check=True)
        port = subprocess.check_output(["docker", "port", container, "5432/tcp"], text=True).strip().split(":")[-1]
        model = ThreadingHTTPServer(("127.0.0.1", 0), ModelHandler)
        self.addCleanup(model.server_close)
        threading.Thread(target=model.serve_forever, daemon=True).start()
        self.addCleanup(model.shutdown)
        with socket.socket() as listener:
            listener.bind(("127.0.0.1", 0))
            self.port = listener.getsockname()[1]
        self.env = dict(os.environ, CHAT_DB_URL=f"jdbc:postgresql://127.0.0.1:{port}/postgres",
                        CHAT_DB_USER="postgres", CHAT_DB_PASSWORD=password, CHAT_MODEL_API_KEY="test",
                        CHAT_MODEL_BASE_URL=f"http://127.0.0.1:{model.server_port}", SERVER_PORT=str(self.port),
                        SERVER_TOMCAT_THREADS_MAX="1", SERVER_TOMCAT_THREADS_MIN_SPARE="1")
        for _ in range(60):
            if subprocess.run(["docker", "exec", container, "pg_isready", "-h", "127.0.0.1"],
                              stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL).returncode == 0:
                break
            time.sleep(0.5)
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
                            FIRST_DELTA_READ.set()
                        event_type, data = None, []
                return events

        # 分片、工具开始和结束均走真实 HTTP 流，重放同一请求不能重复执行工具。
        stream_path = "/" + api(self.port, "", {})["id"] + "/turns"
        FIRST_DELTA_READ.clear()
        events = stream(stream_path, "流式验证")
        self.assertEqual(["收", "到", "。"], [e["data"] for e in events if e["type"] == "delta"])
        self.assertEqual("done", events[-1]["type"])
        for question, name in [("东京时间", "current_time"), ("整理会议", "read_skill")]:
            request_id = str(uuid4())
            events = stream(stream_path, question, request_id)
            start, finish = [e for e in events if e["type"] == "tool"]
            self.assertEqual(["running", "success"], [e["data"]["status"] for e in (start, finish)])
            self.assertEqual(name, start["data"]["name"])
            self.assertEqual(start["data"]["id"], finish["data"]["id"])
            self.assertTrue(json.loads(start["data"]["arguments"]))
            self.assertTrue(finish["data"]["result"])
            first_delta = next(e for e in events if e["type"] == "delta")
            self.assertLess(events.index(start), events.index(finish))
            self.assertLess(events.index(finish), events.index(first_delta))
            self.assertEqual("done", events[-1]["type"])
            self.assertEqual([finish["data"]], events[-1]["data"]["tools"])
            self.assertEqual([events[-1]], stream(stream_path, question, request_id))
            self.assertEqual(events[-1]["data"], api(self.port, stream_path)[-1])

        # 上游异常断开时，前端应收到中止事件，数据库不能留下伪造的完整轮次。
        failed = stream(stream_path, "中途断流")
        self.assertIn("delta", [e["type"] for e in failed])
        self.assertEqual("error", failed[-1]["type"])
        self.assertEqual(3, len(api(self.port, stream_path)))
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
        self.assertEqual("read_skill", api(self.port, stream_path)[-1]["tools"][0]["name"])
        self.assertEqual(SECRET, send(first, "代号是什么"))
        self.assertEqual("未知", send(second, "代号是什么"))
        self.assertEqual([SECRET, "东京时间", "整理会议", "代号是什么"],
                         [turn["question"] for turn in api(self.port, first)])


if __name__ == "__main__":
    unittest.main()
