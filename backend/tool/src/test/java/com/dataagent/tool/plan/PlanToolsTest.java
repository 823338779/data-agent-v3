package com.dataagent.tool.plan;

import com.dataagent.model.plan.*;
import com.dataagent.model.tool.StartWorkflowResult;
import com.dataagent.model.tool.UpdatePlanResult;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.model.ToolContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;

class PlanToolsTest {
    private final WriteTodosTool write = new WriteTodosTool();
    private final ToolContext context = new ToolContext(Map.of());
    private final JsonMapper json = JsonMapper.builder().build();
    private final String create = """
            {"goal":"核对","todos":[{"id":"1","title":"查","status":"IN_PROGRESS"}]}
            """;

    @Test void writeReturnsControlRequest() {
        for (String input : java.util.List.of(create, create.replace("goal", "planId"))) {
            ToolCall call = new ToolCall("c", "function", "write_todos", input);
            assertEquals(json.readValue(input, WriteTodosArguments.class),
                    assertInstanceOf(UpdatePlanResult.class, write.invoke(call, context)).change());
        }
    }

    @Test void acceptsBothInputShapes() {
        JsonNode schema = json.readTree(write.getToolDefinition().inputSchema());
        assertEquals(json.readTree("[\"todos\"]"), schema.get("required"));
        assertFalse(schema.at("/properties/todos/items/required").toString().contains("note"));
        for (String invalid : java.util.List.of("{", create.replace("IN_PROGRESS","WAIT"), create.replace("goal","version"))) {
            assertThrows(IllegalArgumentException.class, () -> write.parse(invalid));
        }
    }

    @Test void onlyDelegatesToRegisteredAnalyst() {
        DelegateAgentTool tool = new DelegateAgentTool();
        assertEquals(new StartWorkflowResult("agent-knowledge-analyst", "核对口径"),
                tool.execute(new DelegateAgentArguments("knowledge-analyst", "核对口径"), context));
        assertThrows(IllegalArgumentException.class, () -> tool.execute(new DelegateAgentArguments("developer","编辑"), context));
        assertThrows(IllegalArgumentException.class, () -> tool.execute(new DelegateAgentArguments("knowledge-analyst"," "), context));
    }
}
