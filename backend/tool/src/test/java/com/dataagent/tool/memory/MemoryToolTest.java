package com.dataagent.tool.memory;

import com.dataagent.model.memory.MemoryDeleteArguments;
import com.dataagent.model.memory.MemoryItem;
import com.dataagent.model.memory.MemorySearchArguments;
import com.dataagent.model.memory.MemorySearchResponse;
import com.dataagent.model.memory.MemorySnapshot;
import com.dataagent.model.memory.MemoryUpsertArguments;
import com.dataagent.model.tool.AwaitUserInputResult;
import com.dataagent.model.tool.ToolReceiptResult;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.model.ToolContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;

class MemoryToolTest {
    private final ToolContext context = new ToolContext(Map.of());
    private final UUID owner = UUID.randomUUID();
    private final UUID id = UUID.randomUUID();
    private final StubUserMemoryService userMemoryService = new StubUserMemoryService();
    private final MemoryTool<MemorySearchArguments, MemorySearchResponse> search = new MemorySearchTool(userMemoryService);
    private final MemoryTool<MemoryUpsertArguments, AwaitUserInputResult> upsert = new MemoryUpsertTool(userMemoryService);
    private final MemoryTool<MemoryDeleteArguments, AwaitUserInputResult> delete = new MemoryDeleteTool(userMemoryService);
    private final JsonMapper json = JsonMapper.builder().build();

    @BeforeEach void bind() {
        for (MemoryTool<?, ?> tool : List.of(search, upsert, delete)) tool.bind(owner);
    }

    private ToolCall call(MemoryTool<?, ?> tool, String input) {
        return new ToolCall("c1", "function", tool.getToolDefinition().name(), input);
    }

    private AwaitUserInputResult propose(MemoryTool<?, ?> tool, String input) {
        return assertInstanceOf(AwaitUserInputResult.class, tool.invoke(call(tool, input), context));
    }

    @Test void toolsHaveIndependentContractsAndDynamicTags() {
        schema(search, "memory_search", Set.of("tags"), List.of("tags"));
        schema(upsert, "memory_upsert", Set.of("id", "content", "tags"), List.of("content", "tags"));
        schema(delete, "memory_delete", Set.of("id"), List.of("id"));
        for (MemoryTool<?, ?> tool : List.of(search, upsert, delete)) {
            assertTrue(tool.getToolDefinition().description().contains("[]"));
            tool.refreshTags(List.of("偏好", "单位"));
            assertTrue(tool.getToolDefinition().description().contains("[\"偏好\",\"单位\"]"));
            tool.refreshTags(List.of("已换"));
            assertFalse(tool.getToolDefinition().description().contains("[\"偏好\",\"单位\"]"));
        }
    }

    private void schema(MemoryTool<?, ?> tool, String name, Set<String> fields, List<String> required) {
        assertEquals(name, tool.getToolDefinition().name());
        JsonNode schema = json.readTree(tool.getToolDefinition().inputSchema());
        assertEquals(fields, schema.get("properties").propertyNames());
        assertEquals(required, List.of(json.treeToValue(schema.get("required"), String[].class)));
        assertFalse(schema.get("additionalProperties").asBoolean());
    }

    @Test void searchUsesOnlyBoundAccount() {
        userMemoryService.stored = new MemorySnapshot(new MemoryItem(id, "PostgreSQL", List.of("SQL")), 4);
        ToolReceiptResult response = assertInstanceOf(ToolReceiptResult.class,
                search.invoke(call(search, "{\"tags\":[\" SQL \",\"SQL\",\"sql\"]}"), context));
        assertEquals("memory_search", response.receipt().name());
        assertEquals(List.of("SQL", "sql"), userMemoryService.tags);
        assertEquals(owner, userMemoryService.userId);
        JsonNode item = json.readTree(response.receipt().toToolResponse().responseData()).at("/items/0");
        assertEquals(Set.of("id", "content", "tags"), item.propertyNames());
        assertEquals(id.toString(), item.path("id").asString());
        assertEquals(search.call("{\"tags\":[\"SQL\",\"sql\"]}", context), response.receipt().toToolResponse().responseData());
    }

    @Test void rejectsInvalidFieldsAndForgedAuthority() {
        String save = "{\"content\":\"金额\",\"tags\":[\"偏好\"]";
        for (String input : List.of(save + ",\"id\":null}", save + ",\"id\":\"\"}", save + ",\"id\":\"invalid\"}",
                save + ",\"id\":\"1-1-1-1-1\"}", save + ",\"userId\":\"u\"}", save + ",\"confirmed\":true}",
                save + ",\"action\":\"delete\"}", "{\"tags\":[\"a\"],\"content\":\" \"}", "{\"tags\":[\"a\"]}",
                "{\"content\":\"x\"}", "{\"content\":\"x\",\"tags\":[]}", "{\"content\":7,\"tags\":[\"a\"]}")) {
            assertThrows(IllegalArgumentException.class, () -> upsert.invoke(call(upsert, input), context), input);
        }
        for (String input : List.of("{\"tags\":[]}", "{\"tags\":[\"  \"]}", "{\"tags\":[1]}", "{}",
                "{\"action\":\"search\",\"tags\":[\"SQL\"]}", save + "}", "broken")) {
            assertThrows(IllegalArgumentException.class, () -> search.invoke(call(search, input), context), input);
        }
        for (String input : List.of("{}", "{\"id\":null}", "{\"id\":\"" + id + "\",\"action\":\"delete\"}",
                "{\"id\":\"" + id + "\",\"tags\":[\"SQL\"]}")) {
            assertThrows(IllegalArgumentException.class, () -> delete.invoke(call(delete, input), context), input);
        }
    }

    @Test void proposesExactlyOneChange() {
        AwaitUserInputResult create = propose(upsert, "{\"content\":\"金额默认以万元展示\",\"tags\":[\"金额\",\" 金额 \"]}");
        assertEquals("memory", create.pendingQuestion().questionKind());
        assertEquals("c1", create.pendingQuestion().toolCallId());
        assertThrows(UnsupportedOperationException.class,
                () -> upsert.call("{\"content\":\"万元\",\"tags\":[\"金额\"]}", context));
        assertNotNull(create.memoryChange().after().id());
        assertNull(create.memoryChange().before());
        assertEquals(List.of("金额"), create.memoryChange().after().tags());
        assertFalse(create.pendingQuestion().allowFreeText());
        assertEquals(List.of("confirmMemoryCreate", "cancelMemory"), create.pendingQuestion().allowedActions());

        userMemoryService.stored = new MemorySnapshot(new MemoryItem(id, "金额默认以万元展示", List.of("金额")), 7);
        String update = """
                {"id":"%s","content":"金额默认以亿元展示","tags":["金额","展示偏好"]}
                """.formatted(id);
        AwaitUserInputResult edit = propose(upsert, update);
        assertEquals(userMemoryService.stored, edit.memoryChange().before());
        assertEquals(new MemoryItem(id, "金额默认以亿元展示", List.of("金额", "展示偏好")), edit.memoryChange().after());
        String preview = edit.pendingQuestion().questionText();
        for (String part : List.of(id.toString(), "金额默认以万元展示", "金额默认以亿元展示", "金额", "展示偏好")) {
            assertTrue(preview.contains(part), preview);
        }
        AwaitUserInputResult retag = propose(upsert, update.replace("亿元", "万元"));
        assertEquals(userMemoryService.stored.item().content(), retag.memoryChange().after().content());
        assertNotEquals(edit.pendingQuestion().confirmationId(), retag.pendingQuestion().confirmationId());

        String removal = "{\"id\":\"" + id + "\"}";
        AwaitUserInputResult remove = propose(delete, removal);
        assertNull(remove.memoryChange().after());
        assertTrue(remove.pendingQuestion().questionText().contains("金额默认以万元展示"));
        assertEquals(owner, userMemoryService.userId);
        userMemoryService.stored = null;
        assertEquals("记忆不存在", assertThrows(IllegalArgumentException.class, () -> propose(upsert, update)).getMessage());
        assertEquals("记忆不存在", assertThrows(IllegalArgumentException.class, () -> propose(delete, removal)).getMessage());
    }

    @Test void confirmationDistinguishesOneTagFromTwoAndEscapesTagLineBreaks() {
        userMemoryService.stored = new MemorySnapshot(new MemoryItem(id, "万元", List.of("金额、偏好")), 1);
        String request = "{\"id\":\"" + id + "\",\"content\":\"万元\",\"tags\":%s}";
        String one = propose(upsert, request.formatted("[\"金额、偏好\"]")).pendingQuestion().questionText();
        String two = propose(upsert, request.formatted("[\"金额\",\"偏好\"]")).pendingQuestion().questionText();
        assertNotEquals(one, two);
        String multiline = propose(upsert, request.formatted("[\"金额\\n新标签    其他\"]")).pendingQuestion().questionText();
        assertTrue(multiline.contains("金额\\n新标签    其他"));
        String quoted = "[\"金\\\"额\",\"新偏好\"]";
        assertTrue(propose(upsert, request.formatted(quoted)).pendingQuestion().questionText().contains(quoted));
    }
}
