package com.dataagent.runtime.toolexecutor;

import com.dataagent.runtime.agent.OverAllState;
import com.dataagent.runtime.agent.RunnableConfig;

import java.util.Optional;

/** 工具调用所属的运行配置和工作状态，供拦截器直接读取。 */
public final class ToolCallExecutionContext {
    private final RunnableConfig config;
    private final OverAllState state;

    public ToolCallExecutionContext(RunnableConfig config, OverAllState state) {
        this.config = config;
        this.state = state;
    }

    public RunnableConfig config() {
        return config;
    }

    public OverAllState state() {
        return state;
    }

    public Optional<String> threadId() {
        return Optional.ofNullable(config.threadId());
    }

    /** 仅返回运行配置中实际提供的检查点标识。 */
    public Optional<String> checkpointId() {
        return config.metadata("checkpointId").map(String.class::cast);
    }
}
