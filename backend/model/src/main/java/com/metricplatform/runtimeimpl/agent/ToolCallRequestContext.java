package com.metricplatform.runtimeimpl.agent;

import java.util.Map;

import lombok.Data;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ToolContext;

/** 标识模型请求的单次工具调用，供前后回调关联同一条记录。 */
@Data
public final class ToolCallRequestContext {
    /** 工具和监听器从 Spring AI ToolContext 读取调用归属时使用的键。 */
    public static final String SESSION_ID = "sessionId";
    public static final String RUN_ID = "runId";
    public static final String MODEL_ITERATION = "modelIteration";
    public static final String ASSISTANT_MESSAGE_SEQUENCE = "assistantMessageSequence";

    /** 用户会话 ID。 */
    private final String sessionId;
    /** 本次提问的运行 ID。 */
    private final String runId;
    /** 发起调用的模型轮次。 */
    private final int modelIteration;
    /** 发起这批调用的助手消息在运行内的序号。 */
    private final int assistantMessageSequence;
    /** 模型提供的调用 ID、工具名和原始参数。 */
    private final AssistantMessage.ToolCall toolCall;

    /** 从同批工具共用的上下文取得运行信息，并关联模型给出的单次调用。 */
    public static ToolCallRequestContext from(ToolContext context, AssistantMessage.ToolCall call) {
        Map<String, Object> values = context.getContext();
        return new ToolCallRequestContext((String) values.get(SESSION_ID), (String) values.get(RUN_ID),
                (int) values.get(MODEL_ITERATION), (int) values.get(ASSISTANT_MESSAGE_SEQUENCE), call);
    }
}
