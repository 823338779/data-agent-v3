package com.dataagent.tool;

import com.dataagent.model.agent.AgentRunContext;
import com.dataagent.model.tool.AgentTool;
import com.dataagent.model.tool.ToolExecutionResult;
import com.dataagent.model.tool.ToolReceiptResult;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.util.JsonHelper;

/** 工具统一解析和执行。运行时保留控制结果，Spring AI 字符串接口只返回业务数据。 */
public abstract class AbstractTool<I, O> implements AgentTool {
    protected static final JsonHelper JSON_HELPER = new JsonHelper();

    @Override
    public final ToolExecutionResult invoke(ToolCall call, ToolContext batch) {
        Map<String, Object> values = new LinkedHashMap<>(batch.getContext());
        values.put(AgentRunContext.TOOL_CALL_ID, call.id());
        O response = executeInput(call.arguments(), new ToolContext(values));
        if (response instanceof ToolExecutionResult result) return result;
        return new ToolReceiptResult(ToolResultPart.of(
                new ToolResponseMessage.ToolResponse(call.id(), call.name(), serialize(response))));
    }

    protected static String toolCallId(ToolContext context) {
        if (context == null || !(context.getContext().get(AgentRunContext.TOOL_CALL_ID) instanceof String id)) {
            throw new UnsupportedOperationException("待答工具必须由运行时调用");
        }
        return id;
    }

    @Override
    public String call(String input) {
        return call(input, null);
    }

    @Override
    public final String call(String input, ToolContext context) {
        O response = executeInput(input, context);
        if (response instanceof ToolExecutionResult) {
            throw new UnsupportedOperationException("控制结果必须由运行时处理");
        }
        return serialize(response);
    }

    protected O executeInput(String input, ToolContext context) {
        return execute(parse(input), context);
    }

    protected abstract I parse(String input);

    public abstract O execute(I input, ToolContext context);

    protected String serialize(O response) {
        return JSON_HELPER.toJson(response);
    }
}
