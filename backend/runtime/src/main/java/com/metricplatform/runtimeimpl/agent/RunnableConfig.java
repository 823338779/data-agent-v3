package com.metricplatform.runtimeimpl.agent;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** 一次提问的会话标识、只读元数据以及供 Hook 跨轮共享的临时上下文。 */
public final class RunnableConfig {
    public static final String AGENT_NAME_KEY = "_AGENT_";

    private final String threadId;
    private final Map<String, Object> metadata;
    private final Map<String, Object> context = new ConcurrentHashMap<>();

    public RunnableConfig(String threadId, Map<String, Object> metadata) {
        this.threadId = threadId;
        this.metadata = Map.copyOf(metadata);
    }

    public String threadId() {
        return threadId;
    }

    public Optional<Object> metadata(String key) {
        return Optional.ofNullable(metadata.get(key));
    }

    public Optional<Map<String, Object>> metadata() {
        return Optional.of(metadata);
    }

    public Map<String, Object> context() {
        return context;
    }
}
