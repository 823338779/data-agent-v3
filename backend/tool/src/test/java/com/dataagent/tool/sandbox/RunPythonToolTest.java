package com.dataagent.tool.sandbox;

import com.dataagent.model.account.AccountToolContext;
import com.dataagent.model.tool.AgentTool;
import com.dataagent.model.sandbox.RunPythonArguments;
import com.dataagent.model.sandbox.SandboxFile;
import com.dataagent.model.sandbox.SandboxResult;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class RunPythonToolTest {
    @Test
    void missingAccountPrecedesMalformedInput() {
        RunPythonTool python = new RunPythonTool((owner, sessionId, code) -> fail("不能执行"));
        assertEquals("请登录后执行 Python 脚本。", assertThrows(IllegalArgumentException.class,
                () -> python.execute(new RunPythonArguments("pass"), new ToolContext(Map.of()))).getMessage());
        assertEquals("请登录后执行 Python 脚本。", assertThrows(IllegalArgumentException.class, () -> python.call("{")).getMessage());
    }

    @Test
    void rejectsMissingOrInvalidSessionId() {
        RunPythonTool python = new RunPythonTool((owner, sessionId, code) -> fail("不能执行"));
        AccountToolContext account = new AccountToolContext(UUID.randomUUID(), "repo", "hidden", 1L, null);
        assertThrows(IllegalArgumentException.class, () -> python.execute(
                new RunPythonArguments("pass"),
                new ToolContext(Map.of(AccountToolContext.TOOL_CONTEXT_KEY, account))));
        for (String badSession : List.of("", "../other", "a/b", "x".repeat(101))) {
            ToolContext ctx = new ToolContext(Map.of(
                    AccountToolContext.TOOL_CONTEXT_KEY, account,
                    AgentTool.SESSION_ID, badSession));
            assertThrows(IllegalArgumentException.class, () -> python.execute(new RunPythonArguments("pass"), ctx));
        }
    }

    @Test
    void returnsFilesAtTopLevelAndDocumentsWorkspacePersistence() {
        RunPythonTool python = new RunPythonTool((owner, sessionId, code) -> {
            assertEquals("chat_01", sessionId);
            return new SandboxResult(0, "ok", "", List.of(new SandboxFile("a.txt", 2, "/file")));
        });
        String description = python.getToolDefinition().description();
        assertFalse(description.contains("工作目录"));
        assertFalse(description.contains("/workspace"));
        assertFalse(description.contains("/work/output"));
        ToolContext context = new ToolContext(Map.of(
                AccountToolContext.TOOL_CONTEXT_KEY,
                new AccountToolContext(UUID.randomUUID(), "repo", "hidden", 1L, null),
                AgentTool.SESSION_ID, "chat_01"));
        assertEquals("ok", python.execute(new RunPythonArguments("pass"), context).stdout());
        String result = python.call("{\"code\":\"pass\"}", context);
        assertEquals("/file", JsonMapper.builder().build().readTree(result).at("/files/0/downloadUrl").asString());
    }

    @Test
    void usesLoggedInIdentityAndBoundsUtf8Code() {
        UUID owner = UUID.randomUUID();
        AccountToolContext account = new AccountToolContext(owner, "repo", "hidden", 1L, null);
        ToolContext context = new ToolContext(Map.of(
                AccountToolContext.TOOL_CONTEXT_KEY, account,
                AgentTool.SESSION_ID, "sess-1"));
        String code = "中".repeat(21845) + "a";
        RunPythonTool tool = new RunPythonTool((user, sessionId, source) -> {
            assertEquals(owner, user);
            assertEquals("sess-1", sessionId);
            assertEquals(code, source);
            return new SandboxResult(0, "ok", "", List.of());
        });
        assertEquals("run_python", tool.getToolDefinition().name());
        String input = "{\"code\":\"" + code + "\"}";
        assertEquals("ok", JsonMapper.builder().build().readTree(tool.call(input, context)).path("stdout").asString());
        assertThrows(IllegalArgumentException.class, () -> tool.call(input));
        for (String bad : List.of("{}", "{\"code\":\"  \"}", "{\"code\":17}", "{\"code\":\"pass\",\"id\":2}",
                "{\"code\":\"" + code + "b\"}")) {
            assertThrows(IllegalArgumentException.class, () -> tool.call(bad, context));
        }
    }
}
