package com.dataagent.model.memory;

import java.util.List;

public record GetMemoryArguments(List<String> namespace, String key) {}
