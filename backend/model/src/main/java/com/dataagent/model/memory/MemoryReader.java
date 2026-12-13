package com.dataagent.model.memory;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** 模型可检索记忆、读取变更前的版本，写入由确认事务负责。 */
public interface MemoryReader {
    List<String> listTags(UUID userId);
    List<MemoryItem> search(UUID userId, List<String> tags);
    Optional<MemorySnapshot> find(UUID userId, UUID id);
}
