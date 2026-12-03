package dev.tool.memory;

import java.util.List;
import java.util.Map;

record SaveMemoryRequest(List<String> namespace, String key, Map<String, Object> value) {}

