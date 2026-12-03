"""先构建 sandbox 镜像，再运行真实容器和后端下载链路。"""
from io import BytesIO
import json
import os
import unittest
from urllib.error import HTTPError
from urllib.request import urlopen
from uuid import uuid4
from xml.etree import ElementTree
from zipfile import ZipFile

from test_chat import BackendTest, ModelHandler, api


class OfficeModel(ModelHandler):
    def next_tool(self, messages):
        if messages[-1]["role"] == "tool":
            args = json.loads(messages[-2]["tool_calls"][0]["function"]["arguments"])
            if args["title"] == "回滚样例":
                self.server.failed_artifact = json.loads(messages[-1]["content"])["url"]
                messages[-1]["content"] = "故障"
        return super().next_tool(messages)


@unittest.skipUnless(os.environ.get("CHAT_TEST_SANDBOX") == "1", "需要本机的 Office 沙箱镜像")
class OfficeSandboxTest(BackendTest):
    model_handler = OfficeModel

    def test_generated_files_survive_restart_and_belong_to_session(self):
        backend = self.start_backend()
        session = api(self.port, "", {})["id"]
        other = api(self.port, "", {})["id"]
        path = f"/{session}/turns"
        base = f"http://127.0.0.1:{self.port}"
        downloads = []
        for fmt in ("docx", "pptx"):
            args = {"format": fmt, "title": "项目回顾", "sections": [
                {"heading": "进度", "paragraphs": ["已完成第一阶段。"]},
                {"heading": "计划", "paragraphs": ["周五验收。"]}]}
            question = "tool-fixture " + json.dumps(["generate_office", args], ensure_ascii=False)
            token = str(uuid4())
            turn = list(self.stream_events(path, question, token))[-1]["data"]
            call, = turn["tools"]
            self.assertEqual("success", call["status"], call["result"])
            artifact = json.loads(call["result"])
            url = artifact["url"]
            self.assertTrue(url.startswith(f"/api/sessions/{session}/artifacts/"))
            with urlopen(base + url) as response:
                self.assertIn("attachment", response.headers["Content-Disposition"])
                self.assertIn("openxmlformats", response.headers["Content-Type"])
                data = response.read()
            with ZipFile(BytesIO(data)) as archive:
                self.assertIsNone(archive.testzip())
                entries = (["word/document.xml"] if fmt == "docx" else
                           ["ppt/slides/slide1.xml", "ppt/slides/slide2.xml", "ppt/slides/slide3.xml"])
                texts = ["".join(ElementTree.fromstring(archive.read(name)).itertext()) for name in entries]
                for expected in ("项目回顾", "进度", "已完成第一阶段。", "计划", "周五验收。"):
                    self.assertIn(expected, "".join(texts))
                if fmt == "pptx":
                    # 只覆盖占位符的宽度会丢失版式继承的坐标，造成标题与正文在左上角重叠。
                    for entry in entries[1:]:
                        slide = ElementTree.fromstring(archive.read(entry))
                        title, body = slide.findall(".//{*}spPr/{*}xfrm")
                        title_bottom = int(title.find("{*}off").get("y")) + int(title.find("{*}ext").get("cy"))
                        self.assertGreater(int(body.find("{*}off").get("y")), title_bottom)
            with self.assertRaises(HTTPError) as missing:
                urlopen(base + url.replace(session, other))
            self.assertEqual(404, missing.exception.code)
            missing.exception.close()
            self.assertEqual(turn, api(self.port, path, {"requestId": token, "question": question}))
            downloads.append((url, data))
        self.stop(backend)
        self.start_backend()
        for url, data in downloads:
            with urlopen(base + url) as response:
                self.assertEqual(data, response.read())

    def test_failed_generation_and_uncommitted_files(self):
        self.start_backend()
        path = "/" + api(self.port, "", {})["id"] + "/turns"
        args = {"format": "pdf", "title": "无效格式", "sections": [{"heading": "测试", "paragraphs": ["正文"]}]}

        def generate():
            return api(self.port, path, {"requestId": str(uuid4()), "question": "tool-fixture " +
                       json.dumps(["generate_office", args], ensure_ascii=False)})

        # 先检查无效格式的回执，只有成功生成文件后才模拟模型故障。
        call, = generate()["tools"]
        self.assertEqual("failed", call["status"])
        self.assertNotIn("url", json.loads(call["result"]))
        args.update(format="docx", title="回滚样例")
        with self.assertRaises(HTTPError) as failure:
            generate()
        self.assertEqual(502, failure.exception.code)
        failure.exception.close()
        self.assertEqual(1, len(api(self.port, path)))
        with self.assertRaises(HTTPError) as missing:
            urlopen(f"http://127.0.0.1:{self.port}" + self.model.failed_artifact)
        self.assertEqual(404, missing.exception.code)
        missing.exception.close()
