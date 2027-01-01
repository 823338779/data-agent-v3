package com.dataagent.app.sandbox;

import com.dataagent.model.account.AccountToolContext;
import com.dataagent.model.agent.AgentLoopState;
import com.dataagent.model.tool.AgentTool;
import com.dataagent.model.sandbox.PythonOutput;
import com.dataagent.model.sandbox.SandboxDockerProperties;
import com.dataagent.model.sandbox.SandboxMountProperties;
import com.dataagent.model.sandbox.SandboxResult;
import com.dataagent.model.sandbox.SandboxStorageProperties;
import com.dataagent.model.tool.ToolReceiptResult;
import com.dataagent.runtime.hook.AgentHooks;
import com.dataagent.runtime.toolexecutor.ToolExecutor;
import com.dataagent.sandbox.WorkspaceMountClient;
import com.dataagent.tool.sandbox.RunPythonTool;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.execution.DefaultToolExecutionExceptionProcessor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import software.amazon.awssdk.services.sts.StsClient;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class SandboxServiceTest {
    private final UUID owner = UUID.randomUUID();
    private final SandboxS3Stub backend = new SandboxS3Stub();
    private final SandboxStsStub stsStub = new SandboxStsStub();
    private final SandboxStorageProperties storage = new SandboxStorageProperties();
    private final SandboxDockerProperties docker = new SandboxDockerProperties();
    private final SandboxFileStore store = new SandboxFileStore(backend.client(), storage);
    private final SandboxCredentialIssuer issuer = new SandboxCredentialIssuer(stsProvider(stsStub.client()), storage, docker);
    private final List<String> mountEvents = new CopyOnWriteArrayList<>();
    private HttpServer mountServer;
    private ObjectProvider<WorkspaceMountClient> mountClient;
    private volatile int unmountStatus = 200;
    private volatile int mountStatus = 200;

    private static ObjectProvider<StsClient> stsProvider(StsClient client) {
        StaticListableBeanFactory factory = new StaticListableBeanFactory();
        factory.addBean("sts", client);
        return factory.getBeanProvider(StsClient.class);
    }

    private static ObjectProvider<WorkspaceMountClient> mountProvider(WorkspaceMountClient client) {
        StaticListableBeanFactory factory = new StaticListableBeanFactory();
        if (client != null) {
            factory.addBean("mount", client);
        }
        return factory.getBeanProvider(WorkspaceMountClient.class);
    }

    @BeforeEach
    void startMountServer() throws IOException {
        mountServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mountServer.createContext("/", this::serveMount);
        mountServer.start();
        SandboxMountProperties mountProps = new SandboxMountProperties();
        mountProps.setRequestTimeoutSeconds(5);
        mountProps.setFlushTimeoutSeconds(5);
        mountClient = mountProvider(new WorkspaceMountClient(
                HttpClient.newHttpClient(),
                URI.create("http://127.0.0.1:" + mountServer.getAddress().getPort()),
                mountProps));
    }

    @AfterEach
    void stopMountServer() {
        mountServer.stop(0);
    }

    @Test
    void mountsRunsUnmountsAndListsFiles() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<Thread> executing = new AtomicReference<>();
        SandboxService service = new SandboxService(request -> {
            assertEquals("/mnt/ws/" + request.runId(), request.workspaceHostPath());
            assertEquals("test-session-token", request.uploadCredentials().sessionToken());
            executing.set(Thread.currentThread());
            entered.countDown();
            try {
                assertTrue(release.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException ex) {
                throw new AssertionError(ex);
            }
            backend.objects.put(request.outputPrefix() + "result.txt", new byte[]{1});
            return new PythonOutput(0, request.code(), "");
        }, store, issuer, mountClient, docker);
        FutureTask<SandboxResult> call = new FutureTask<>(() -> service.execute(owner, "chat_01", "first"));
        Thread caller = new Thread(call);
        caller.start();
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        assertFalse(call.isDone());
        assertSame(caller, executing.get());
        release.countDown();
        SandboxResult result = call.get(5, TimeUnit.SECONDS);
        assertEquals("first", result.stdout());
        assertEquals("result.txt", result.files().get(0).name());
        assertEquals(List.of("mount", "unmount"), mountEvents);
    }

    @Test
    void runtimeMarksFailureUnmountsAndRemovesOnlyThisRunsFiles() {
        backend.objects.put("sandbox/other.txt", new byte[]{1});
        RunPythonTool tool = new RunPythonTool(new SandboxService(request -> {
            backend.objects.put(request.outputPrefix() + "partial", new byte[]{2});
            throw new IllegalStateException("文件上传失败");
        }, store, issuer, mountClient, docker));
        AccountToolContext account = new AccountToolContext(owner, "repo", "token", 1L, null);
        ToolContext context = new ToolContext(Map.of(
                AccountToolContext.TOOL_CONTEXT_KEY, account,
                AgentTool.SESSION_ID, "chat_01"));
        AssistantMessage.ToolCall call = new AssistantMessage.ToolCall("c", "function", "run_python", "{\"code\":\"pass\"}");
        ToolExecutor executor = new ToolExecutor(new DefaultToolExecutionExceptionProcessor(false),
                new AgentHooks(List.of()), List.of());
        ToolReceiptResult result = assertInstanceOf(ToolReceiptResult.class,
                executor.invoke(new AgentLoopState(List.of()), tool, call, context));
        assertTrue(result.receipt().isError());
        assertTrue(result.receipt().toString().contains("文件上传失败"));
        assertFalse(result.receipt().toString().contains("downloadUrl"));
        assertEquals(List.of("sandbox/other.txt"), List.copyOf(backend.objects.keySet()));
        assertEquals(List.of("mount", "unmount"), mountEvents);
    }

    @Test
    void failsOverallWhenWritebackUnmountFailsEvenIfScriptSucceeded() {
        unmountStatus = 500;
        SandboxService service = new SandboxService(request -> new PythonOutput(0, "ok", ""),
                store, issuer, mountClient, docker);
        assertThrows(IllegalStateException.class, () -> service.execute(owner, "chat_01", "print(1)"));
        assertEquals(List.of("mount", "unmount"), mountEvents);
    }

    @Test
    void skipsRunnerWhenMountFails() {
        mountStatus = 409;
        SandboxService service = new SandboxService(request -> fail("挂载失败不能启动脚本"),
                store, issuer, mountClient, docker);
        assertThrows(IllegalStateException.class, () -> service.execute(owner, "chat_01", "print(1)"));
        assertEquals(List.of("mount"), mountEvents);
    }

    @Test
    void skipsUnmountWhenRunnerCouldNotBeStopped() {
        SandboxService service = new SandboxService(request -> {
            throw new com.dataagent.sandbox.SandboxRunnerNotStoppedException("runner still running");
        }, store, issuer, mountClient, docker);
        assertThrows(com.dataagent.sandbox.SandboxRunnerNotStoppedException.class,
                () -> service.execute(owner, "chat_01", "print(1)"));
        assertEquals(List.of("mount"), mountEvents);
    }

    private void serveMount(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        byte[] req = exchange.getRequestBody().readAllBytes();
        int status;
        String resp;
        if ("/v1/mounts".equals(path)) {
            mountEvents.add("mount");
            status = mountStatus;
            String runId = tools.jackson.databind.json.JsonMapper.builder().build().readTree(req).path("runId").asString();
            resp = status == 200
                    ? "{\"runId\":\"" + runId + "\",\"hostPath\":\"/mnt/ws/" + runId + "\"}"
                    : "{\"error\":\"locked\"}";
        } else {
            mountEvents.add("unmount");
            status = unmountStatus;
            resp = status == 200 ? "{\"status\":\"UNMOUNTED\"}" : "{\"error\":\"writeback failed\"}";
        }
        byte[] bytes = resp.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}
