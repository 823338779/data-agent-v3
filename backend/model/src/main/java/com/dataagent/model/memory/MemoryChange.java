package com.dataagent.model.memory;

/** 用户实际审阅的变更。新增无原值，删除无新值。 */
public record MemoryChange(String operation, MemorySnapshot before, MemoryItem after) {}
