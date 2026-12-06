package com.metricplatform.runtimeimpl.memory;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

public interface MemoryStore {
    Optional<Map<String, Object>> findValue(UUID userId, List<String> namespace, String key);
    void put(UUID userId, List<String> namespace, String key, Map<String, Object> value);
}
