package com.metricplatform.runtimeimpl.agent;

import java.util.Map;
import java.util.concurrent.CompletableFuture;

/** 每轮推理前，按当前模型请求的消息和工具配置检查上下文窗口。 */
@FunctionalInterface
public interface AgentHook {
    /** 工作消息列表，默认按顺序追加；整体替换使用 {@link OverAllState.ReplaceAllWith}。 */
    String MESSAGES = "messages";
    /** config.context() 中本轮的 ChatOptions，包含发给模型的工具定义。 */
    String MODEL_OPTIONS = "modelOptions";

    /**
     * 从当前状态读取输入，返回本节点的更新。运行时合并后再执行下一个 Hook。
     * 空 Map 表示跳过更新，整体替换消息使用 {@link OverAllState.ReplaceAllWith}。
     * 会话 ID 在 config.threadId()，运行 ID 在 config.metadata("runId")，模型轮次在 state 的 modelIteration 中。
     */
    CompletableFuture<Map<String, Object>> beforeModel(OverAllState state, RunnableConfig config);
}
