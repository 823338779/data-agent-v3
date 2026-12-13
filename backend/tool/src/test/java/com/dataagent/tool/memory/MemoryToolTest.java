package com.dataagent.tool.memory;

import com.dataagent.model.memory.MemoryItem;
import com.dataagent.model.memory.MemorySnapshot;
import com.dataagent.model.tool.AwaitUserInputResult;
import com.dataagent.model.tool.ToolReceiptResult;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;

class MemoryToolTest {
    private final UUID owner = UUID.randomUUID();
    private final UUID id = UUID.randomUUID();
    private final StubMemoryReader reader = new StubMemoryReader();
    private final MemoryTool tool = new MemoryTool(reader);
    private final JsonMapper json = JsonMapper.builder().build();

    @BeforeEach void bind() {
        tool.bind(owner, false);
    }

    private ToolCall call(String input) {
        return new ToolCall("c1", "function", "memory", input);
    }

    private AwaitUserInputResult propose(String input) {
        return assertInstanceOf(AwaitUserInputResult.class, tool.execute(call(input)));
    }

    @Test void searchUsesOnlyBoundAccount() {
        reader.stored = new MemorySnapshot(new MemoryItem(id, "PostgreSQL", List.of("SQL")), 4);
        ToolReceiptResult response = assertInstanceOf(ToolReceiptResult.class,
                tool.execute(call("{\"action\":\"search\",\"tags\":[\" SQL \",\"SQL\",\"sql\"]}")));
        assertEquals(List.of("SQL", "sql"), reader.tags);
        assertEquals(owner, reader.userId);
        JsonNode item = json.readTree(response.receipt().toToolResponse().responseData()).at("/items/0");
        assertEquals(Set.of("id", "content", "tags"), item.propertyNames());
        assertEquals(id.toString(), item.path("id").asString());
    }

    @Test void rejectsInvalidFieldsAndForgedAuthority() {
        String save = "{\"action\":\"upsert\",\"content\":\"金额\",\"tags\":[\"偏好\"]";
        for (String input : List.of(save + ",\"id\":null}", save + ",\"id\":\"\"}", save + ",\"id\":\"invalid\"}",
                save + ",\"id\":\"1-1-1-1-1\"}", save + ",\"userId\":\"u\"}", save + ",\"confirmed\":true}",
                "{\"action\":\"upsert\",\"tags\":[\"a\"],\"content\":\" \"}", "{\"action\":\"upsert\"}",
                "{\"action\":\"search\",\"tags\":[]}", "{\"action\":\"search\",\"tags\":[\"  \"]}",
                "{\"action\":\"search\",\"tags\":[1]}", "{\"action\":\"delete\"}", "{\"action\":\"create\"}")) {
            assertThrows(IllegalArgumentException.class, () -> MemoryTool.parse(input), input);
        }
    }

    @Test void proposesExactlyOneChange() {
        tool.refreshTags();
        assertTrue(tool.getToolDefinition().description().contains("[]"));
        assertEquals(json.readTree("[\"search\",\"upsert\",\"delete\"]"),
                json.readTree(tool.getToolDefinition().inputSchema()).at("/properties/action/enum"));
        AwaitUserInputResult create = propose("{\"action\":\"upsert\",\"content\":\"万元\",\"tags\":[\" 金额 \",\"金额\"]}");
        assertNotNull(create.memoryChange().after().id());
        assertNull(create.memoryChange().before());
        assertEquals(List.of("金额"), create.memoryChange().after().tags());
        assertFalse(create.pendingQuestion().allowFreeText());
        assertEquals(List.of("confirmMemoryCreate", "cancelMemory"), create.pendingQuestion().allowedActions());

        reader.stored = new MemorySnapshot(new MemoryItem(id, "金额默认以万元展示", List.of("金额")), 7);
        String update = """
                {"action":"upsert","id":"%s","content":"金额默认以亿元展示","tags":["金额","展示偏好"]}
                """.formatted(id);
        AwaitUserInputResult edit = propose(update);
        assertEquals(reader.stored, edit.memoryChange().before());
        assertEquals(new MemoryItem(id, "金额默认以亿元展示", List.of("金额", "展示偏好")), edit.memoryChange().after());
        String preview = edit.pendingQuestion().questionText();
        for (String part : List.of(id.toString(), "金额默认以万元展示", "金额默认以亿元展示", "金额", "展示偏好")) {
            assertTrue(preview.contains(part), preview);
        }
        AwaitUserInputResult retag = propose(update.replace("亿元", "万元"));
        assertEquals(reader.stored.item().content(), retag.memoryChange().after().content());
        assertNotEquals(edit.pendingQuestion().confirmationId(), retag.pendingQuestion().confirmationId());

        String delete = "{\"action\":\"delete\",\"id\":\"" + id + "\"}";
        AwaitUserInputResult remove = propose(delete);
        assertNull(remove.memoryChange().after());
        assertTrue(remove.pendingQuestion().questionText().contains("金额默认以万元展示"));
        assertEquals(owner, reader.userId);
        reader.stored = null;
        for (String input : List.of(update, delete)) {
            assertEquals("记忆不存在", assertThrows(IllegalArgumentException.class, () -> propose(input)).getMessage());
        }
    }

    @Test void confirmationDistinguishesOneTagFromTwoAndEscapesTagLineBreaks() {
        reader.stored = new MemorySnapshot(new MemoryItem(id, "万元", List.of("金额、偏好")), 1);
        String request = "{\"action\":\"upsert\",\"id\":\"" + id + "\",\"content\":\"万元\",\"tags\":%s}";
        String one = propose(request.formatted("[\"金额、偏好\"]")).pendingQuestion().questionText();
        String two = propose(request.formatted("[\"金额\",\"偏好\"]")).pendingQuestion().questionText();
        assertNotEquals(one, two);
        String multiline = propose(request.formatted("[\"金额\\n新标签    其他\"]")).pendingQuestion().questionText();
        assertTrue(multiline.contains("金额\\n新标签    其他"));
        String quoted = "[\"金\\\"额\",\"新偏好\"]";
        assertTrue(propose(request.formatted(quoted)).pendingQuestion().questionText().contains(quoted));
    }

    @Test void workflowCannotProposeChanges() {
        tool.bind(owner, true);
        tool.refreshTags();
        JsonNode schema = json.readTree(tool.getToolDefinition().inputSchema());
        assertEquals(json.readTree("[\"search\"]"), schema.at("/properties/action/enum"));
        assertEquals(Set.of("action", "tags"), schema.get("properties").propertyNames());
        assertFalse(tool.getToolDefinition().description().contains("upsert"));
        for (String input : List.of("{\"action\":\"upsert\",\"content\":\"万元\",\"tags\":[\"金额\"]}",
                "{\"action\":\"delete\",\"id\":\"" + id + "\"}")) {
            assertEquals("工作流只能查询长期记忆", assertThrows(IllegalArgumentException.class, () -> propose(input)).getMessage());
        }
    }
}
