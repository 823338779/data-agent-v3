package com.dataagent.tool.sandbox;

import com.dataagent.model.account.AccountToolContext;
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
    void usesLoggedInIdentityAndBoundsUtf8Code() {
        UUID owner = UUID.randomUUID();
        AccountToolContext account = new AccountToolContext(owner, "repo", "hidden", 1L, null);
        ToolContext context = new ToolContext(Map.of(AccountToolContext.TOOL_CONTEXT_KEY, account));
        String code = "中".repeat(21845) + "a";
        RunPythonTool tool = new RunPythonTool((user, source) -> {
            assertEquals(owner, user);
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
