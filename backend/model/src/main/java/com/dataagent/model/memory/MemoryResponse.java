package com.dataagent.model.memory;

import java.util.Map;

public record MemoryResponse(String message, Map<String, Object> value) {}
