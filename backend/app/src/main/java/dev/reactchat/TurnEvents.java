package dev.reactchat;

import com.alibaba.cloud.ai.graph.agent.interceptor.ToolCallHandler;
import com.alibaba.cloud.ai.graph.agent.interceptor.ToolCallRequest;
import com.alibaba.cloud.ai.graph.agent.interceptor.ToolCallResponse;
import com.alibaba.cloud.ai.graph.agent.interceptor.ToolInterceptor;
import dev.tool.git.GiteaTool;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.ai.util.json.JsonParser;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/** 单轮执行的事件出口；模型与工具线程共享同一份有序调用记录。 */
final class TurnEvents extends ToolInterceptor {
    static final String DELTA = "delta";
    static final String TOOL = "tool";
    static final String DONE = "done";
    static final String ERROR = "error";
    private static final String SUCCESS = "success";
    private static final String FAILED = "failed";
    private static final String INTERCEPTOR_NAME = "chat_tool_events";

    /** type 标识事件类型，data 为文本增量、工具记录、最终轮次或错误说明。 */
    record Event(String type, Object data) { }
    /** id 是调用标识，name 是工具名，arguments、status 和 result 描述本次调用及结果。 */
    record ToolCall(String id, String name, String arguments, String status, String result) { }

    /** 按完成顺序保存每次工具调用的最终记录。 */
    private final List<ToolCall> calls = new ArrayList<>();
    /** 流式请求的客户端事件接收器，同步请求仅收集工具记录。 */
    private final Consumer<Event> sink;

    TurnEvents(Consumer<Event> sink) {
        this.sink = sink;
    }

    boolean streaming() {
        return sink != null;
    }

    synchronized void emit(String type, Object data) {
        if (streaming()) {
            sink.accept(new Event(type, data));
        }
    }

    synchronized List<ToolCall> tools() {
        return List.copyOf(calls);
    }

    @Override
    public String getName() {
        return INTERCEPTOR_NAME;
    }

    @Override
    public ToolCallResponse interceptToolCall(ToolCallRequest request, ToolCallHandler handler) {
        // 调用返回或抛出异常后，只生成一条记录并推送给前端。
        ToolCallResponse response;
        try {
            response = handler.call(request);
        } catch (RuntimeException failure) {
            recordCall(request, FAILED, "工具执行失败");
            throw failure;
        }
        boolean failed = response.isError() || GiteaTool.failed(request.getToolName(), response.getResult())
                || (OfficeTool.NAME.equals(request.getToolName()) && JsonParser.fromJson(response.getResult(), JsonNode.class).has("error"));
        recordCall(request, failed ? FAILED : SUCCESS, response.getResult());
        return response;
    }

    private synchronized void recordCall(ToolCallRequest request, String status, String result) {
        ToolCall call = new ToolCall(request.getToolCallId(), request.getToolName(), request.getArguments(), status, result);
        calls.add(call);
        emit(TOOL, call);
    }
}
