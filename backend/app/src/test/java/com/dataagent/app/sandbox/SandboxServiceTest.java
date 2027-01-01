package com.dataagent.app.sandbox;

import com.dataagent.model.account.AccountToolContext;
import com.dataagent.model.agent.AgentLoopState;
import com.dataagent.model.sandbox.PythonOutput;
import com.dataagent.model.sandbox.SandboxDockerProperties;
import com.dataagent.model.sandbox.SandboxResult;
import com.dataagent.model.sandbox.SandboxStorageProperties;
import com.dataagent.model.tool.AgentTool;
import com.dataagent.model.tool.ToolReceiptResult;
import com.dataagent.runtime.hook.AgentHooks;
import com.dataagent.runtime.toolexecutor.ToolExecutor;
import com.dataagent.tool.sandbox.RunPythonTool;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.execution.DefaultToolExecutionExceptionProcessor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import software.amazon.awssdk.services.sts.StsClient;

import java.util.List;
import java.util.Map;
import java.util.UUID;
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

    private static ObjectProvider<StsClient> stsProvider(StsClient client) {
        StaticListableBeanFactory factory = new StaticListableBeanFactory();
        factory.addBean("sts", client);
        return factory.getBeanProvider(StsClient.class);
    }

    @Test
    void passesWorkspacePathAndCredentialsAndListsFiles() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<Thread> executing = new AtomicReference<>();
        SandboxService service = new SandboxService(request -> {
            assertEquals("data-agent-exports/" + owner + "/chat_01/workspaces", request.workspacePath());
            assertEquals("test-session-token", request.workspaceCredentials().sessionToken());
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
        }, store, issuer, storage);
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
    }

    @Test
    void runtimeMarksFailureAndRemovesOnlyThisRunsFiles() {
        backend.objects.put("sandbox/other.txt", new byte[]{1});
        RunPythonTool tool = new RunPythonTool(new SandboxService(request -> {
            backend.objects.put(request.outputPrefix() + "partial", new byte[]{2});
            throw new IllegalStateException("文件上传失败");
        }, store, issuer, storage));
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
    }
}
