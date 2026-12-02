package dev.reactchat;

import com.alibaba.cloud.ai.graph.agent.interceptor.ToolCallHandler;
import com.alibaba.cloud.ai.graph.agent.interceptor.ToolCallRequest;
import com.alibaba.cloud.ai.graph.agent.interceptor.ToolCallResponse;
import com.alibaba.cloud.ai.graph.agent.interceptor.ToolInterceptor;
import org.springframework.ai.chat.messages.ToolResponseMessage;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/** 单轮执行的事件出口；模型与工具线程共享同一份有序调用记录。 */
final class TurnEvents extends ToolInterceptor {
    static final String DELTA = "delta";
    static final String TOOL = "tool";
    static final String DONE = "done";
    static final String ERROR = "error";
    private static final String RUNNING = "running";
    private static final String SUCCESS = "success";
    private static final String FAILED = "failed";
    private static final String INTERCEPTOR_NAME = "chat_tool_events";

    /** type 标识事件类型，data 为文本增量、工具记录、最终轮次或错误说明。 */
    record Event(String type, Object data) { }
    /** id 关联开始与结束事件，arguments 和 result 保留框架传递的内容。 */
    record ToolCall(String id, String name, String arguments, String status, String result) { }

    /** 按首次执行的顺序保存每次工具调用的最新状态。 */
    private final Map<String, ToolCall> calls = new LinkedHashMap<>();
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
        return List.copyOf(calls.values());
    }

    @Override
    public String getName() {
        return INTERCEPTOR_NAME;
    }

    @Override
    public ToolCallResponse interceptToolCall(ToolCallRequest request, ToolCallHandler handler) {
        // 拦截器记录实际开始执行的工具，并保留框架结果消息中缺少的调用参数和成功状态。
        recordCall(request, RUNNING, null, true);
        ToolCallResponse response;
        try {
            response = handler.call(request);
        } catch (RuntimeException failure) {
            recordCall(request, FAILED, "工具执行失败", true);
            throw failure;
        }
        recordCall(request, response.isError() ? FAILED : SUCCESS, response.getResult(), false);
        return response;
    }

    /** 用框架的工具完成消息关联调用参数与模型收到的结果。 */
    synchronized void toolFinished(ToolResponseMessage message) {
        for (ToolResponseMessage.ToolResponse result : message.getResponses()) {
            ToolCall call = calls.get(result.id());
            if (call != null) {
                String status = RUNNING.equals(call.status()) ? FAILED : call.status();
                ToolCall finished = new ToolCall(call.id(), call.name(), call.arguments(), status, result.responseData());
                calls.put(finished.id(), finished);
                emit(TOOL, finished);
            }
        }
    }

    private synchronized void recordCall(ToolCallRequest request, String status, String result, boolean publish) {
        ToolCall call = new ToolCall(request.getToolCallId(), request.getToolName(), request.getArguments(), status, result);
        calls.put(call.id(), call);
        if (publish) {
            emit(TOOL, call);
        }
    }
}
