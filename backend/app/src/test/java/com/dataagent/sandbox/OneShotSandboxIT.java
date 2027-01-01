package com.dataagent.sandbox;

import com.dataagent.app.api.SandboxFileController;
import com.dataagent.app.config.PythonSandboxConfiguration;
import com.dataagent.model.account.AccountPrincipal;
import com.dataagent.model.account.AccountToolContext;
import com.dataagent.model.sandbox.SandboxDockerProperties;
import com.dataagent.model.sandbox.SandboxResult;
import com.dataagent.model.tool.AgentTool;
import com.dataagent.app.sandbox.SandboxFileStore;
import com.dataagent.tool.sandbox.RunPythonTool;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** 显式连接专用测试 Docker Engine 和私有 S3/MinIO，使用随机执行与用户身份。 */
class OneShotSandboxIT {
    private final JsonMapper json = JsonMapper.builder().build();
    private final UUID owner = UUID.randomUUID();
    private final String sessionId = "it-" + UUID.randomUUID();
    private final ToolContext identity = new ToolContext(Map.of(
            AccountToolContext.TOOL_CONTEXT_KEY, new AccountToolContext(owner, "test", "unused", 1L, null),
            AgentTool.SESSION_ID, sessionId));

    private SandboxResult execute(RunPythonTool tool, String code) {
        return json.readValue(tool.call(json.writeValueAsString(Map.of("code", code)), identity), SandboxResult.class);
    }

    @Test
    void retrievesFileAfterContainerRemovalAndStartsFresh() throws Exception {
        String host = required("SANDBOX_TEST_DOCKER_HOST");
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("app.sandbox.enabled", "true");
        properties.put("app.sandbox.docker.host", host);
        properties.put("app.sandbox.docker.key-store", required("SANDBOX_TEST_DOCKER_KEY_STORE"));
        properties.put("app.sandbox.docker.key-store-password", required("SANDBOX_TEST_DOCKER_KEY_STORE_PASSWORD"));
        properties.put("app.sandbox.docker.trust-store", required("SANDBOX_TEST_DOCKER_TRUST_STORE"));
        properties.put("app.sandbox.docker.trust-store-password", required("SANDBOX_TEST_DOCKER_TRUST_STORE_PASSWORD"));
        properties.put("app.sandbox.docker.active-deadline-seconds", "60");
        properties.put("app.sandbox.docker.image", required("SANDBOX_TEST_DOCKER_IMAGE"));
        properties.put("app.sandbox.docker.storage-endpoint", required("SANDBOX_TEST_DOCKER_STORAGE_ENDPOINT"));
        properties.put("app.sandbox.docker.uploader-network", required("SANDBOX_TEST_DOCKER_UPLOADER_NETWORK"));
        properties.put("app.sandbox.storage.endpoint", required("SANDBOX_TEST_S3_ENDPOINT"));
        properties.put("app.sandbox.storage.bucket", required("SANDBOX_TEST_S3_BUCKET"));
        properties.put("app.sandbox.storage.access-key", required("SANDBOX_TEST_S3_ACCESS_KEY"));
        properties.put("app.sandbox.storage.secret-key", required("SANDBOX_TEST_S3_SECRET_KEY"));
        properties.put("app.sandbox.storage.sts-access-key", required("SANDBOX_TEST_S3_STS_ACCESS_KEY"));
        properties.put("app.sandbox.storage.sts-secret-key", required("SANDBOX_TEST_S3_STS_SECRET_KEY"));
        properties.put("app.sandbox.mount.endpoint", required("SANDBOX_TEST_MOUNT_ENDPOINT"));
        properties.put("app.sandbox.mount.key-store", required("SANDBOX_TEST_MOUNT_KEY_STORE"));
        properties.put("app.sandbox.mount.key-store-password", required("SANDBOX_TEST_MOUNT_KEY_STORE_PASSWORD"));
        properties.put("app.sandbox.mount.trust-store", required("SANDBOX_TEST_MOUNT_TRUST_STORE"));
        properties.put("app.sandbox.mount.trust-store-password", required("SANDBOX_TEST_MOUNT_TRUST_STORE_PASSWORD"));
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("it", properties));
            context.register(SandboxConfiguration.class, PythonSandboxConfiguration.class, SandboxFileController.class);
            context.scan("com.dataagent.sandbox", "com.dataagent.app.sandbox", "com.dataagent.tool.sandbox");
            context.refresh();
            RunPythonTool tool = context.getBean(RunPythonTool.class);
            SandboxFileController controller = context.getBean(SandboxFileController.class);
            SandboxResult result = execute(tool, """
                    from pathlib import Path
                    Path('/work/output/result.txt').write_text(''.join(f'{i},{i*i}\\n' for i in range(1,101)))
                    print('100 行')
                    """);
            assertEquals("100 行\n", result.stdout());
            assertEquals(1, result.files().size());
            UUID run = UUID.fromString(result.files().get(0).downloadUrl().split("/")[4]);
            try {
                assertTrue(gone(context, run));
                ByteArrayOutputStream data = new ByteArrayOutputStream();
                controller.download(new AccountPrincipal(owner, "owner", ""), run, "result.txt").getBody().writeTo(data);
                StringBuilder expected = new StringBuilder();
                for (int i = 1; i <= 100; i++) expected.append(i).append(',').append(i * i).append('\n');
                assertEquals(expected.toString(), data.toString(StandardCharsets.UTF_8));
                assertEquals(404, controller.download(new AccountPrincipal(UUID.randomUUID(), "other", ""),
                        run, "result.txt").getStatusCode().value());
            } finally {
                context.getBean(SandboxFileStore.class).deleteRun(owner, run);
            }
            assertTrue(execute(tool, """
                    from pathlib import Path
                    import os
                    assert not Path('/work/output/result.txt').exists()
                    assert not Path('/var/run/docker.sock').exists()
                    assert not any(k.startswith('S3_') for k in os.environ)
                    import socket
                    assert socket.gethostbyname('localhost') == '127.0.0.1'
                    assert all(name == 'lo' for _, name in socket.if_nameindex())
                    assert os.getuid() == 10001
                    assert not os.access('/work/script/main.py', os.W_OK)
                    assert not os.access('/work', os.W_OK)
                    """).files().isEmpty());
            assertTrue(assertThrows(IllegalStateException.class, () -> execute(tool, "raise ValueError('IT failure')"))
                    .getMessage().contains("IT failure"));
            assertAll(
                    () -> {
                        SandboxResult large = execute(tool, """
                                import sys
                                print('中文A'*20000)
                                print('错误B'*20000, file=sys.stderr)
                                """);
                        for (String output : new String[]{large.stdout(), large.stderr()}) {
                            assertTrue(output.endsWith("[已截断]"));
                            assertTrue(output.getBytes(StandardCharsets.UTF_8).length <= 8192);
                        }
                    },
                    () -> {
                        SandboxResult late = execute(tool, """
                                from pathlib import Path
                                import time
                                if Path('status').is_dir():
                                    Path('status/done').write_text('FAILED')
                                    time.sleep(2)
                                Path('/work/output/late.txt').write_text('complete')
                                """);
                        assertEquals(1, late.files().size());
                        UUID lateRun = UUID.fromString(late.files().get(0).downloadUrl().split("/")[4]);
                        context.getBean(SandboxFileStore.class).deleteRun(owner, lateRun);
                    });
            context.getBean(SandboxDockerProperties.class).setActiveDeadlineSeconds(3);
            IllegalStateException timeout = assertThrows(IllegalStateException.class,
                    () -> execute(tool, "import time; time.sleep(60)"));
            assertTrue(timeout.getMessage().contains("超时"), timeout::getMessage);
            assertTrue(allGone(context));
        }
    }

    private String required(String name) {
        String value = System.getenv(name);
        assertNotNull(value, "请设置 " + name + "，仅连接专用测试环境");
        return value;
    }

    private boolean gone(AnnotationConfigApplicationContext context, UUID id) throws InterruptedException {
        String filters = URLEncoder.encode(json.writeValueAsString(
                Map.of("label", List.of("sandbox-run-id=" + id))), StandardCharsets.UTF_8);
        return engineGet(context, "/containers/json?all=true&filters=" + filters).isEmpty()
                && engineGet(context, "/volumes?filters=" + filters).path("Volumes").isEmpty();
    }

    private boolean allGone(AnnotationConfigApplicationContext context) throws InterruptedException {
        String filters = URLEncoder.encode(json.writeValueAsString(
                Map.of("label", List.of("app=data-agent-python-sandbox"))), StandardCharsets.UTF_8);
        return engineGet(context, "/containers/json?all=true&filters=" + filters).isEmpty()
                && engineGet(context, "/volumes?filters=" + filters).path("Volumes").isEmpty();
    }

    private JsonNode engineGet(AnnotationConfigApplicationContext context, String path)
            throws InterruptedException {
        return context.getBean(DockerEngineClient.class).command("GET", path, null,
                System.nanoTime() + TimeUnit.SECONDS.toNanos(10));
    }
}
