package com.dataagent.model.memory;

import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import java.util.List;

@JsonPropertyOrder({"namespace", "key"})
public record MemoryKey(List<String> namespace, String key) {}
