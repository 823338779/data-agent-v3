"""使用真实 Agent 工具节点验证进程内跨会话记忆。"""
import json
from concurrent.futures import ThreadPoolExecutor
from uuid import uuid4

from test_chat import BackendTest, ModelHandler, SECRET, api


class MemoryModelHandler(ModelHandler):
    def next_tool(self, messages):
        user_index = max(i for i, message in enumerate(messages) if message["role"] == "user")
        question = messages[user_index]["content"]
        if question in ("记忆候选检查", "记忆整理检查"):
            skill = "session-summarize" if question == "记忆候选检查" else "memory-organization"
            calls = [("read_skill", {"skill_name": skill}), ("getMemory", {}), ("getMemory", {"offset": 20})]
            step = sum(m["role"] == "tool" for m in messages[user_index + 1:])
            return calls[step] if step < len(calls) else None
        return super().next_tool(messages)


class MemoryTest(BackendTest):
    model_handler = MemoryModelHandler

    def setUp(self):
        super().setUp()
        self.model.requests = []
        self.model.fail_summary = False
        self.env["SERVER_TOMCAT_THREADS_MAX"] = "4"

    def session(self):
        return "/" + api(self.port, "", {})["id"] + "/turns"

    def call(self, path, name, args, request_id=None):
        question = "tool-fixture " + json.dumps([name, args])
        turn = api(self.port, path, {"requestId": request_id or str(uuid4()), "question": question})
        self.assertEqual([name], [tool["name"] for tool in turn["tools"]])
        return turn

    def result(self, turn):
        self.assertEqual("success", turn["tools"][0]["status"], turn["tools"])
        return json.loads(turn["tools"][0]["result"])

    def test_save_get_replace_and_delete_across_sessions(self):
        self.start_backend()
        first, second = self.session(), self.session()
        api(self.port, first, {"requestId": str(uuid4()), "question": SECRET})
        functions = [tool["function"] for tool in self.model.requests[-1]["tools"]]
        names = [tool["name"] for tool in functions]
        self.assertTrue({"saveMemory", "getMemory", "deleteMemory"} <= set(names), names)
        self.assertEqual(len(names), len(set(names)))
        for tool in functions:
            if tool["name"] in {"saveMemory", "getMemory", "deleteMemory"}:
                self.assertFalse({"namespace", "user_id"} & tool["parameters"]["properties"].keys())
            if tool["name"] == "getMemory":
                self.assertFalse({"key", "offset"} & set(tool["parameters"].get("required", [])))
        value = {"text": "简洁中文", "scope": "default"}
        self.assertEqual("saved", self.result(self.call(first, "saveMemory", {"key": "reply-style", "value": value}))["operation"])
        self.assertEqual(value, self.result(self.call(second, "getMemory", {"key": "reply-style"}))["value"])
        new_value = {"text": "详细中文"}
        self.call(second, "saveMemory", {"key": "reply-style", "value": new_value})
        self.assertEqual(new_value, self.result(self.call(first, "getMemory", {"key": "reply-style"}))["value"])
        self.assertEqual("deleted", self.result(self.call(first, "deleteMemory", {"key": "reply-style"}))["operation"])
        self.assertEqual("not_found", self.result(self.call(second, "getMemory", {"key": "reply-style"}))["operation"])
        self.assertEqual("not_found", self.result(self.call(second, "deleteMemory", {"key": "reply-style"}))["operation"])
        self.assertEqual("未知", api(self.port, second, {"requestId": str(uuid4()), "question": "代号是什么"})["answer"])

    def test_list_pages_and_invalid_arguments(self):
        self.start_backend()
        path = self.session()
        for index in range(21):
            self.call(path, "saveMemory", {"key": f"k{index:02}", "value": {"text": str(index)}})
        first = self.result(self.call(path, "getMemory", {}))
        second = self.result(self.call(path, "getMemory", {"offset": first["nextOffset"]}))
        self.assertEqual([f"k{i:02}" for i in range(20)], [item["key"] for item in first["items"]])
        self.assertEqual(20, first["nextOffset"])
        self.assertEqual(["k20"], [item["key"] for item in second["items"]])
        self.assertIsNone(second["nextOffset"])
        for name, args in [("getMemory", {"key": ""}), ("deleteMemory", {"key": " "}),
                           ("getMemory", {"offset": -1}), ("saveMemory", {"key": "bad"}),
                           ("saveMemory", {"key": "bad", "value": "plain text"})]:
            with self.subTest(name=name, args=args):
                turn = self.call(self.session(), name, args)
                self.assertEqual("failed", turn["tools"][0]["status"])
                if not isinstance(args.get("value"), str):
                    self.assertEqual("INVALID_ARGUMENT", json.loads(turn["tools"][0]["result"])["code"])
        self.assertEqual(first, self.result(self.call(path, "getMemory", {})))
        self.assertEqual(second, self.result(self.call(path, "getMemory", {"offset": 20})))
        empty = self.result(self.call(path, "getMemory", {"offset": 200}))
        self.assertEqual([], empty["items"])
        self.assertIsNone(empty["nextOffset"])

    def test_distinct_keys_from_concurrent_sessions(self):
        self.start_backend()
        first, second = self.session(), self.session()
        with ThreadPoolExecutor(max_workers=2) as executor:
            calls = [executor.submit(self.call, path, "saveMemory", {"key": key, "value": {"text": key}})
                     for path, key in [(first, "one"), (second, "two")]]
            for call in calls:
                self.assertEqual("saved", self.result(call.result(timeout=30))["operation"])
        listed = self.result(self.call(first, "getMemory", {}))
        self.assertEqual({"one", "two"}, {item["key"] for item in listed["items"]})

    def test_prompt_and_skills_use_store_tools(self):
        self.start_backend()
        path = self.session()
        for skill in ("session-summarize", "memory-organization"):
            turn = self.call(path, "read_skill", {"skill_name": skill})
            text = turn["tools"][0]["result"]
            self.assertIn("getMemory", text)
            self.assertIn("nextOffset", text)
            self.assertNotIn('`memory`', text)
        prompt = "\n".join(m["content"] for m in self.model.requests[-1]["messages"] if m["role"] == "system")
        for name in ("saveMemory", "getMemory", "deleteMemory"):
            self.assertIn(name, prompt)
        self.assertIn("明确要求", prompt)

    def test_candidates_and_organization_do_not_write_memory(self):
        self.start_backend()
        path = self.session()
        for index in range(21):
            self.call(path, "saveMemory", {"key": f"k{index:02}", "value": {"text": str(index)}})
        before = [self.result(self.call(path, "getMemory", {"offset": offset})) for offset in (0, 20)]
        for question in ("记忆候选检查", "记忆整理检查"):
            turn = api(self.port, path, {"requestId": str(uuid4()), "question": question})
            self.assertEqual(["read_skill", "getMemory", "getMemory"], [tool["name"] for tool in turn["tools"]])
        ordinary = api(self.port, path, {"requestId": str(uuid4()), "question": "你好"})
        self.assertEqual("收到", ordinary["answer"])
        self.assertEqual([], ordinary["tools"])
        after = [self.result(self.call(path, "getMemory", {"offset": offset})) for offset in (0, 20)]
        self.assertEqual(before, after)
