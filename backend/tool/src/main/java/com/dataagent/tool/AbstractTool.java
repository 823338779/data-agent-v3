package com.dataagent.tool;

import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.util.JsonHelper;

/** 普通工具在 execute 中使用业务类型，在 call 中适配 Spring AI 的字符串协议。 */
public abstract class AbstractTool<I, O> implements ToolCallback {
    protected static final JsonHelper JSON_HELPER = new JsonHelper();

    @Override
    public String call(String input) {
        return call(input, null);
    }

    @Override
    public String call(String input, ToolContext context) {
        return serialize(execute(parse(input), context));
    }

    protected abstract I parse(String input);

    public abstract O execute(I input, ToolContext context);

    protected String serialize(O response) {
        return JSON_HELPER.toJson(response);
    }
}
