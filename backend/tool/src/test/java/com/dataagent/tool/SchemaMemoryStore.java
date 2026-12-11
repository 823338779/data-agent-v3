package com.dataagent.tool;

import com.dataagent.model.memory.MemoryStore;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

final class SchemaMemoryStore implements MemoryStore {
    public Optional<Map<String, Object>> findValue(UUID userId, List<String> namespace, String key) {
        throw new AssertionError("schema must not read");
    }
    public void put(UUID userId, List<String> namespace, String key, Map<String, Object> value) {
        throw new AssertionError("schema must not write");
    }
}
