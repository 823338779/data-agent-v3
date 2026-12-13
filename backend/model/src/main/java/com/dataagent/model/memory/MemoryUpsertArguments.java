package com.dataagent.model.memory;

import java.util.List;
import java.util.UUID;

public record MemoryUpsertArguments(UUID id, String content, List<String> tags) {}
