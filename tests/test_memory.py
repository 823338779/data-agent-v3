"""按官方示例的 namespace/key/value 接口验证 PostgreSQL Store。"""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import zipfile
from concurrent.futures import ThreadPoolExecutor
from urllib.error import HTTPError
from uuid import uuid4

from test_chat import BackendTest, JAR, SECRET, api

NAMESPACE = ["users", "local-user", "memories"]


class StoreWiringTest(BackendTest):
    def test_single_store_can_be_resolved_without_a_bean_name(self):
        # 使用实际打包依赖和 Spring Bean 解析器，验证按 Store 类型注入不存在歧义。
        with tempfile.TemporaryDirectory(prefix="store-wiring-") as directory:
            root = Path(directory)
            with zipfile.ZipFile(JAR) as jar:
                for name in jar.namelist():
                    if name.startswith(("BOOT-INF/classes/", "BOOT-INF/lib/")):
                        jar.extract(name, root)
            source = root / "StoreWiringCheck.java"
            source.write_text('''
import com.alibaba.cloud.ai.graph.store.Store;
import com.alibaba.cloud.ai.graph.store.stores.DatabaseStore;
import org.springframework.boot.jdbc.autoconfigure.DataSourceProperties;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.context.annotation.AnnotatedBeanDefinitionReader;
import org.springframework.context.annotation.ConfigurationClassPostProcessor;
class StoreWiringCheck {
    public static void main(String[] args) throws Exception {
        var factory = new DefaultListableBeanFactory();
        var properties = new DataSourceProperties();
        properties.setUrl(System.getenv("CHAT_DB_URL"));
        properties.setUsername(System.getenv("CHAT_DB_USER"));
        properties.setPassword(System.getenv("CHAT_DB_PASSWORD"));
        factory.registerSingleton("dataSourceProperties", properties);
        new AnnotatedBeanDefinitionReader(factory).register(Class.forName("dev.reactchat.AgentConfiguration"));
        new ConfigurationClassPostProcessor().postProcessBeanDefinitionRegistry(factory);
        Store store = factory.getBean(Store.class);
        if (!(store instanceof DatabaseStore)) throw new AssertionError("Store is not persistent");
        if (store != factory.getBean(Store.class)) throw new AssertionError("Store is not shared");
    }
}
''', encoding="utf-8")
            classpath = os.pathsep.join([str(root / "BOOT-INF/classes"), str(root / "BOOT-INF/lib/*")])
            result = subprocess.run(["java", "--class-path", classpath, str(source)],
                                    capture_output=True, text=True, timeout=30, env=self.env)
            self.assertEqual(0, result.returncode, result.stdout + result.stderr)


class MemoryTest(BackendTest):
    def setUp(self):
        super().setUp()
        self.model.requests = []
        self.model.fail_summary = False
        self.env["SERVER_TOMCAT_THREADS_MAX"] = "4"

    def session(self):
        return "/" + api(self.port, "", {})["id"] + "/turns"

    def question(self, name, args):
        return "tool-fixture " + json.dumps([name, {"namespace": NAMESPACE, **args}])

    def call(self, path, name, args):
        turn = api(self.port, path, {"requestId": str(uuid4()), "question": self.question(name, args)})
        self.assertEqual([name], [tool["name"] for tool in turn["tools"]])
        self.assertEqual("success", turn["tools"][0]["status"], turn["tools"])
        return json.loads(turn["tools"][0]["result"])

    def test_example_tools_share_store_across_sessions(self):
        self.start_backend()
        first, second = self.session(), self.session()
        api(self.port, first, {"requestId": str(uuid4()), "question": SECRET})
        names = [tool["function"]["name"] for tool in self.model.requests[-1]["tools"]]
        self.assertTrue({"saveMemory", "getMemory"} <= set(names), names)
        self.assertEqual(len(names), len(set(names)))
        value = {"text": "简洁中文", "scope": "default"}
        self.assertEqual("已保存", self.call(first, "saveMemory", {"key": "reply-style", "value": value})["message"])
        self.assertEqual(value, self.call(second, "getMemory", {"key": "reply-style"})["value"])
        self.call(second, "saveMemory", {"key": "reply-style", "value": {"text": "详细中文"}})
        self.assertEqual({"text": "详细中文"}, self.call(first, "getMemory", {"key": "reply-style"})["value"])
        self.assertEqual({"message": "未找到", "value": {}},
                         self.call(second, "getMemory", {"namespace": ["other"], "key": "reply-style"}))
        self.assertEqual("未知", api(self.port, second, {"requestId": str(uuid4()), "question": "代号是什么"})["answer"])
        with ThreadPoolExecutor(max_workers=2) as executor:
            calls = [executor.submit(self.call, path, "saveMemory", {"key": key, "value": {"text": key}})
                     for path, key in [(first, "one"), (second, "two")]]
            for call in calls:
                self.assertEqual("已保存", call.result(timeout=30)["message"])
        for key in ("one", "two"):
            self.assertEqual({"text": key}, self.call(first, "getMemory", {"key": key})["value"])

    def test_failed_turn_keeps_memory_and_committed_retry_is_idempotent(self):
        self.start_backend()
        first, second = self.session(), self.session()
        payload = {"requestId": str(uuid4()), "question": self.question("saveMemory", {
            "key": "reply-style", "value": {"text": "简洁中文"}})}
        self.model.fail_after_memory_save = True
        try:
            with self.assertRaises(HTTPError) as failure:
                api(self.port, first, payload)
            self.assertEqual(502, failure.exception.code)
            failure.exception.close()
        finally:
            self.model.fail_after_memory_save = False
        self.assertEqual([], api(self.port, first))
        self.assertEqual({"text": "简洁中文"}, self.call(second, "getMemory", {"key": "reply-style"})["value"])
        committed = api(self.port, first, payload)
        requests = len(self.model.requests)
        self.assertEqual(committed, api(self.port, first, payload))
        self.assertEqual(requests, len(self.model.requests))
        self.assertEqual(1, len(api(self.port, first)))

    def test_streamed_tools_are_recorded_once(self):
        self.start_backend()
        path = self.session()
        for name, args in [("saveMemory", {"key": "reply-style", "value": {"text": "简洁中文"}}),
                           ("getMemory", {"key": "reply-style"})]:
            events = list(self.stream_events(path, self.question(name, args)))
            tools = [event["data"] for event in events if event["type"] == "tool"]
            done = [event["data"] for event in events if event["type"] == "done"]
            self.assertEqual(1, len(tools))
            self.assertEqual(1, len(done))
            self.assertEqual(name, tools[0]["name"])
            self.assertEqual("success", tools[0]["status"])
            self.assertEqual({"namespace": NAMESPACE, **args}, json.loads(tools[0]["arguments"]))
            self.assertEqual(tools, done[0]["tools"])
            self.assertEqual(tools, api(self.port, path)[-1]["tools"])
            self.assertEqual({"text": "简洁中文"}, json.loads(tools[0]["result"])["value"])
