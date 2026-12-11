package com.dataagent.runtime.helper;

import java.util.function.Consumer;

import com.dataagent.model.agent.AgentEvent;
import com.dataagent.runtime.agent.ReactAgent;
import com.dataagent.model.tool.ToolCallLifecycleListener;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 处理本轮 Agent 的流式事件和异常日志。 */
public final class AgentRunSupport {
    /** 统一归口到 ReactAgent 日志器输出运行时告警。 */
    private static final Logger log = LoggerFactory.getLogger(ReactAgent.class);

    private AgentRunSupport() {}

    /** 仅记录异常类名，避免将敏感请求内容或用户数据直接打入日志。 */
    public static void logFailure(RuntimeException failure) {
        log.warn("对话运行异常：{}", failure.getClass().getSimpleName());
    }

    /** 创建内置的工具生命周期监听器，将工具开始与已落库完成事件实时推送到 SSE 流。 */
    public static ToolCallLifecycleListener sseToolListener(Consumer<AgentEvent> eventConsumer) {
        return new SseToolCallLifecycleListener(eventConsumer);
    }
}
