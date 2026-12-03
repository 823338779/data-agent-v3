package dev.tool.memory;

import java.util.List;

record GetMemoryRequest(List<String> namespace, String key) {}

