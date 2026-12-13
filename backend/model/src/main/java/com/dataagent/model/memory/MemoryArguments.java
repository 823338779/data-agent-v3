package com.dataagent.model.memory;

import java.util.List;
import java.util.UUID;

public record MemoryArguments(String action, UUID id, String content, List<String> tags) {}
