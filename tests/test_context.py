"""验证摘要状态与单次模型请求过滤的分工。"""
import json
from uuid import uuid4

from test_chat import BackendTest, ModelHandler, SECRET, api


class MultiStepModelHandler(ModelHandler):
    def next_tool(self, messages):
        question = next(m for m in reversed(messages) if m["role"] == "user")
        if question["content"] != "连续计算":
            return super().next_tool(messages)
        last = messages[-1]
        value = 1 if last["role"] == "user" else int(json.loads(last["content"]))
        if value < 4:
            return "calculate", {"operation": "ADD", "left": value, "right": 1}


class ContextTest(BackendTest):
    def setUp(self):
        super().setUp()
        self.model.requests = []
        self.model.fail_summary = False

    def configure_filter(self, limit):
        with (self.workdir / "application.properties").open("a", encoding="utf-8") as config:
            config.write(f"chat.context.max-messages={limit}\n")

    def send(self, path, question):
        return api(self.port, path, {"requestId": str(uuid4()), "question": question})

    def test_filter_changes_only_request_and_preserves_checkpoint_history(self):
        self.configure_filter(4)
        process = self.start_backend()
        path = "/" + api(self.port, "", {})["id"] + "/turns"
        self.send(path, SECRET)
        self.send(path, "中间话题一")
        self.send(path, "中间话题二")
        result = self.send(path, "代号是什么")
        self.assertEqual("未知", result["answer"])
        prompt = self.model.requests[-1]["messages"]
        self.assertFalse(any(SECRET in str(m.get("content")) for m in prompt))
        self.assertEqual(4, len([m for m in prompt if m["role"] != "system"]))
        self.assertTrue(any(m["role"] == "system" and "对话助手" in m["content"] for m in prompt))
        self.assertEqual(SECRET, api(self.port, path)[0]["question"])
        self.stop(process)
        self.configure_filter(100)
        self.start_backend()
        # 提高窗口并重启后仍能从检查点看到旧消息，证明过滤未改写图状态。
        self.assertEqual(SECRET, self.send(path, "代号是什么")["answer"])

    def test_filter_bounds_multi_step_loop_while_preserving_question(self):
        self.configure_filter(2)
        self.model.RequestHandlerClass = MultiStepModelHandler
        self.start_backend()
        path = "/" + api(self.port, "", {})["id"] + "/turns"
        turn = self.send(path, "连续计算")
        self.assertEqual(3, len(turn["tools"]))
        self.assertEqual(4, int(json.loads(turn["answer"])))
        prompt = self.model.requests[-1]["messages"]
        self.assertEqual([4], [int(json.loads(m["content"])) for m in prompt if m["role"] == "tool"])
        self.assertEqual("连续计算", next(m for m in prompt if m["role"] == "user")["content"])
        self.assertEqual(3, len([m for m in prompt if m["role"] != "system"]))

    def test_filter_does_not_pin_user_text_that_looks_like_summary(self):
        self.configure_filter(2)
        self.start_backend()
        path = "/" + api(self.port, "", {})["id"] + "/turns"
        self.send(path, "开场")
        self.send(path, "历史对话摘要（供参考）\n" + SECRET)
        self.send(path, "中间话题")
        self.assertEqual("未知", self.send(path, "代号是什么")["answer"])
        self.assertFalse(any(SECRET in str(m.get("content")) for m in self.model.requests[-1]["messages"]))

    def test_filter_preserves_tool_pairs_and_current_question_for_sync_and_stream(self):
        self.configure_filter(3)
        self.start_backend()
        path = "/" + api(self.port, "", {})["id"] + "/turns"
        self.send(path, SECRET)
        self.assertEqual("0.3", self.send(path, "计算小数")["answer"])
        self.send(path, "继续聊天")
        prompt = self.model.requests[-1]["messages"]
        # 最近三条的边界落在旧工具回执上，必须向前补齐 assistant 调用。
        tool = next(m for m in prompt if m["role"] == "tool")
        assistant = next(m for m in prompt if m.get("tool_calls"))
        self.assertEqual(assistant["tool_calls"][0]["id"], tool["tool_call_id"])
        self.assertFalse(any(SECRET in str(m.get("content")) for m in prompt))
        self.assertEqual("继续聊天", prompt[-1]["content"])
        events = list(self.stream_events(path, "计算小数"))
        self.assertEqual("done", events[-1]["type"])
        self.assertEqual("0.3", events[-1]["data"]["answer"])
        tools = [event["data"] for event in events if event["type"] == "tool"]
        self.assertEqual(1, len(tools))
        self.assertEqual("calculate", tools[0]["name"])
        self.assertEqual("success", tools[0]["status"])
        prompt = self.model.requests[-1]["messages"]
        self.assertEqual("tool", prompt[-1]["role"])
        self.assertEqual("计算小数", next(m for m in reversed(prompt) if m["role"] == "user")["content"])
