package com.dataagent.model.memory;

import java.util.List;
import java.util.Map;

public record SaveMemoryArguments(List<String> namespace, String key, Map<String, Object> value) {}
