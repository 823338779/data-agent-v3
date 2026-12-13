package com.dataagent.model.memory;

import java.util.List;
import java.util.UUID;

public record MemoryItem(UUID id, String content, List<String> tags) {
    public MemoryItem {
        tags = List.copyOf(tags);
    }
}
