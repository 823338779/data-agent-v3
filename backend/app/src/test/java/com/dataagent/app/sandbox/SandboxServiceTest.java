package com.dataagent.app.sandbox;

import com.dataagent.model.account.AccountToolContext;
import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AgentRunContext;
import com.dataagent.model.agent.AgentState;
import com.dataagent.runtime.hook.AgentHooks;
import com.dataagent.model.sandbox.PythonOutput;
import com.dataagent.model.sandbox.SandboxResult;
import com.dataagent.model.sandbox.SandboxStorageProperties;
import com.dataagent.model.tool.ToolReceiptResult;
import com.dataagent.runtime.toolexecutor.ToolExecutor;
import org.springframework.ai.tool.execution.DefaultToolExecutionExceptionProcessor;
import com.dataagent.tool.sandbox.RunPythonTool;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ToolContext;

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
    private final SandboxFileStore store = new SandboxFileStore(backend.client(), new SandboxStorageProperties());

    @Test
    void runsOnCallerAndDoesNotReturnUntilFilesAreReady() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<Thread> executing = new AtomicReference<>();
        SandboxService service = new SandboxService((id, code, prefix) -> {
            executing.set(Thread.currentThread());
            entered.countDown();
            try {
                assertTrue(release.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException ex) {
                throw new AssertionError(ex);
            }
            backend.objects.put(prefix + "result.txt", new byte[]{1});
            return new PythonOutput(0, code, "");
        }, store);
        FutureTask<SandboxResult> call = new FutureTask<>(() -> service.execute(owner, "first"));
        Thread caller = new Thread(call);
        caller.start();
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        assertFalse(call.isDone());
        assertSame(caller, executing.get());
        release.countDown();
        SandboxResult result = call.get(5, TimeUnit.SECONDS);
        assertEquals("first", result.stdout());
        assertEquals("result.txt", result.files().get(0).name());
        assertNotEquals(result.files(), service.execute(owner, "second").files());
    }

    @Test
    void runtimeMarksFailureAndRemovesOnlyThisRunsFiles() {
        backend.objects.put("sandbox/other.txt", new byte[]{1});
        RunPythonTool tool = new RunPythonTool(new SandboxService((id, code, prefix) -> {
            backend.objects.put(prefix + "partial", new byte[]{2});
            throw new IllegalStateException("文件上传失败");
        }, store));
        AccountToolContext account = new AccountToolContext(owner, "repo", "token", 1L, null);
        ToolContext context = new ToolContext(Map.of(AccountToolContext.TOOL_CONTEXT_KEY, account));
        AssistantMessage.ToolCall call = new AssistantMessage.ToolCall("c", "function", "run_python", "{\"code\":\"pass\"}");
        AgentRunContext run = new AgentRunContext(new AccountIdentity(owner), "s", "r", "agent", context.getContext(),
                Map.of(call.name(), tool), new AgentState(List.of()), "run", null, false);
        ToolExecutor executor = new ToolExecutor(new DefaultToolExecutionExceptionProcessor(false),
                new AgentHooks(List.of()), List.of());
        ToolReceiptResult result = assertInstanceOf(ToolReceiptResult.class, executor.invoke(run, call, context));
        assertTrue(result.receipt().isError());
        assertTrue(result.receipt().toString().contains("文件上传失败"));
        assertFalse(result.receipt().toString().contains("downloadUrl"));
        assertEquals(List.of("sandbox/other.txt"), List.copyOf(backend.objects.keySet()));
    }
}
