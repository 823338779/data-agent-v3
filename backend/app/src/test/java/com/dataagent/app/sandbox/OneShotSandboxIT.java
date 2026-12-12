package com.dataagent.app.sandbox;

import com.dataagent.app.api.SandboxFileController;
import com.dataagent.app.config.PythonSandboxConfiguration;
import com.dataagent.model.account.AccountPrincipal;
import com.dataagent.model.account.AccountToolContext;
import com.dataagent.model.sandbox.SandboxK8sProperties;
import com.dataagent.model.sandbox.SandboxResult;
import com.dataagent.sandbox.SandboxConfiguration;
import com.dataagent.tool.sandbox.RunPythonTool;
import io.fabric8.kubernetes.client.KubernetesClient;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** 显式指定本地 kind 配置运行，使用本地开发用 MinIO 和随机测试身份。 */
class OneShotSandboxIT {
    private final JsonMapper json = JsonMapper.builder().build();
    private final UUID owner = UUID.randomUUID();
    private final ToolContext identity = new ToolContext(Map.of(AccountToolContext.TOOL_CONTEXT_KEY,
            new AccountToolContext(owner, "test", "unused", 1L, null)));

    private SandboxResult execute(RunPythonTool tool, String code) {
        return json.readValue(tool.call(json.writeValueAsString(Map.of("code", code)), identity), SandboxResult.class);
    }

    @Test
    void retrievesFileAfterPodRemovalAndStartsFresh() throws Exception {
        String kubeconfig = System.getenv("SANDBOX_TEST_KUBECONFIG");
        assertNotNull(kubeconfig, "请设置 SANDBOX_TEST_KUBECONFIG 指向本地 kind 配置");
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("it", Map.of(
                    "app.sandbox.enabled", "true",
                    "app.sandbox.k8s.kubeconfig", kubeconfig,
                    "app.sandbox.k8s.active-deadline-seconds", "60",
                    "app.sandbox.k8s.image", "data-agent/python-sandbox:local",
                    "app.sandbox.k8s.storage-endpoint", "http://host.docker.internal:9000")));
            context.register(SandboxConfiguration.class, PythonSandboxConfiguration.class, SandboxFileController.class);
            context.scan("com.dataagent.sandbox");
            context.refresh();
            KubernetesClient client = context.getBean(KubernetesClient.class);
            assertEquals("127.0.0.1", client.getMasterUrl().getHost());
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
                for (int i = 0; i < 80 && !gone(client, run); i++) Thread.sleep(250);
                assertTrue(gone(client, run));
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
                    assert not Path('/var/run/secrets/kubernetes.io/serviceaccount/token').exists()
                    assert not any(k.startswith('S3_') for k in os.environ)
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
                                Path('output/late.txt').write_text('complete')
                                """);
                        assertEquals(1, late.files().size());
                        UUID lateRun = UUID.fromString(late.files().get(0).downloadUrl().split("/")[4]);
                        context.getBean(SandboxFileStore.class).deleteRun(owner, lateRun);
                    });
            context.getBean(SandboxK8sProperties.class).setActiveDeadlineSeconds(3);
            IllegalStateException timeout = assertThrows(IllegalStateException.class,
                    () -> execute(tool, "import time; time.sleep(60)"));
            assertTrue(timeout.getMessage().contains("超时"), timeout::getMessage);
        }
    }

    private boolean gone(KubernetesClient client, UUID id) {
        return client.pods().inNamespace("agent-sandbox").withLabel("sandbox-run-id", id.toString())
                .list().getItems().isEmpty()
                && client.configMaps().inNamespace("agent-sandbox").withName("python-" + id).get() == null;
    }
}
