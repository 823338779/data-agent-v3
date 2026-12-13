package com.dataagent.tool.memory;

import com.dataagent.model.memory.MemoryDeleteArguments;
import com.dataagent.model.memory.MemoryItem;
import com.dataagent.model.memory.MemorySearchArguments;
import com.dataagent.model.memory.MemorySearchResponse;
import com.dataagent.model.memory.MemorySnapshot;
import com.dataagent.model.memory.MemoryUpsertArguments;
import com.dataagent.model.memory.MemoryWriteResponse;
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
    private final MemoryTool<MemoryUpsertArguments, MemoryWriteResponse> upsert = new MemoryUpsertTool(userMemoryService);
    private final MemoryTool<MemoryDeleteArguments, MemoryWriteResponse> delete = new MemoryDeleteTool(userMemoryService);
    private final JsonMapper json = JsonMapper.builder().build();

    @BeforeEach void bind() {
        for (MemoryTool<?, ?> tool : List.of(search, upsert, delete)) tool.bind(owner);
    }

    private ToolCall call(MemoryTool<?, ?> tool, String input) {
        return new ToolCall("c1", "function", tool.getToolDefinition().name(), input);
    }

    private MemoryWriteResponse write(MemoryTool<?, MemoryWriteResponse> tool, String input) {
        ToolReceiptResult result = assertInstanceOf(ToolReceiptResult.class, tool.invoke(call(tool, input), context));
        assertEquals(tool.getToolDefinition().name(), result.receipt().name());
        return json.readValue(result.receipt().toToolResponse().responseData(), MemoryWriteResponse.class);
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

    @Test void writesImmediatelyAndReturnsOrdinaryReceipts() {
        MemoryWriteResponse created = write(upsert, "{\"content\":\"金额默认以万元展示\",\"tags\":[\"金额\",\" 金额 \"]}");
        assertEquals("created", created.status());
        assertNotNull(created.id());
        assertEquals(owner, userMemoryService.userId);
        assertEquals(new MemoryItem(created.id(), "金额默认以万元展示", List.of("金额")), userMemoryService.stored.item());

        String update = """
                {"id":"%s","content":"金额默认以亿元展示","tags":["金额","展示偏好"]}
                """.formatted(created.id());
        assertEquals(new MemoryWriteResponse("updated", created.id()), write(upsert, update));
        assertEquals(owner, userMemoryService.userId);
        assertEquals(new MemoryItem(created.id(), "金额默认以亿元展示", List.of("金额", "展示偏好")),
                userMemoryService.stored.item());

        assertEquals(new MemoryWriteResponse("deleted", created.id()), write(delete, "{\"id\":\"" + created.id() + "\"}"));
        assertEquals(owner, userMemoryService.userId);
        assertNull(userMemoryService.stored);
    }

    @Test void missingIdDoesNotCreateOrDeleteAnotherMemory() {
        MemorySnapshot other = new MemorySnapshot(new MemoryItem(UUID.randomUUID(), "万元", List.of("金额")), 7);
        userMemoryService.stored = other;
        String update = "{\"id\":\"" + id + "\",\"content\":\"亿元\",\"tags\":[\"金额\"]}";
        String removal = "{\"id\":\"" + id + "\"}";
        assertEquals("记忆不存在", assertThrows(IllegalArgumentException.class, () -> write(upsert, update)).getMessage());
        assertEquals("记忆不存在", assertThrows(IllegalArgumentException.class, () -> write(delete, removal)).getMessage());
        assertEquals(owner, userMemoryService.userId);
        assertEquals(other, userMemoryService.stored);
    }

    @Test void reportsVersionConflictsWithoutOverwritingTheStoredItem() {
        MemorySnapshot current = new MemorySnapshot(new MemoryItem(id, "万元", List.of("金额")), 7);
        userMemoryService.stored = current;
        userMemoryService.conflict = true;
        MemoryWriteResponse conflict = new MemoryWriteResponse("conflict", id);
        assertEquals(conflict, write(upsert, "{\"id\":\"" + id + "\",\"content\":\"亿元\",\"tags\":[\"金额\"]}"));
        assertEquals(conflict, write(delete, "{\"id\":\"" + id + "\"}"));
        assertEquals(current, userMemoryService.stored);
    }

    @Test void stringCallbackKeepsDistinctTagsAndEscapedCharacters() {
        String save = "{\"content\":\"万元\",\"tags\":[\"金额、偏好\",\"金额\",\"偏好\",\"金\\\"额\",\"金额\\n单位\"]}";
        MemoryWriteResponse created = json.readValue(upsert.call(save), MemoryWriteResponse.class);
        assertEquals("created", created.status());
        assertEquals(new MemoryItem(created.id(), "万元", List.of("金额、偏好", "金额", "偏好", "金\"额", "金额\n单位")),
                userMemoryService.stored.item());
    }
}
