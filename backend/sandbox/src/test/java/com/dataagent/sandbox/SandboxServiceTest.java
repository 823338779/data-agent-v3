package com.dataagent.sandbox;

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
    void passesWorkspacePathAndCredentialsAndListsChangedWorkspaceFiles() throws Exception {
        String wsPrefix = SandboxCredentialIssuer.workspacePrefix(owner, "chat_01");
        backend.objects.put(wsPrefix + "old.txt", new byte[]{9});
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<Thread> executing = new AtomicReference<>();
        SandboxService service = new SandboxService(request -> {
            assertEquals("data-agent-exports/" + owner + "/chat_01/workspaces", request.workspacePath());
            assertEquals("test-session-token", request.workspaceCredentials().sessionToken());
            executing.set(Thread.currentThread());
            entered.countDown();
            try {
                assertTrue(release.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException ex) {
                throw new AssertionError(ex);
            }
            backend.objects.put(wsPrefix + "result.txt", new byte[]{1});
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
        assertEquals(1, result.files().size());
        assertEquals("result.txt", result.files().get(0).name());
        assertEquals("/api/sandbox/sessions/chat_01/files/result.txt", result.files().get(0).downloadUrl());
    }

    @Test
    void runtimeMarksFailureAndRetainsWorkspaceChanges() {
        String wsPrefix = SandboxCredentialIssuer.workspacePrefix(owner, "chat_01");
        RunPythonTool tool = new RunPythonTool(new SandboxService(request -> {
            backend.objects.put(wsPrefix + "partial.csv", new byte[]{2});
            throw new IllegalStateException("Python 退出码 1");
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
        assertTrue(result.receipt().toString().contains("Python 退出码 1"));
        assertFalse(result.receipt().toString().contains("downloadUrl"));
        assertTrue(backend.objects.containsKey(wsPrefix + "partial.csv"));
    }
}
