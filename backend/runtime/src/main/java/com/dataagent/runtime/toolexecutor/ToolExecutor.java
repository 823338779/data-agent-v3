package com.dataagent.runtime.toolexecutor;

import com.dataagent.model.agent.AgentRunContext;
import com.dataagent.model.tool.ToolExecutionResult;
import com.dataagent.model.tool.ToolReceiptResult;
import com.dataagent.runtime.helper.ConversationTranscript;
import com.dataagent.runtime.hook.AgentHooks;
import com.dataagent.runtime.interceptor.ToolInterceptor;
import com.dataagent.tool.AbstractTool;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.execution.ToolExecutionException;
import org.springframework.ai.tool.execution.ToolExecutionExceptionProcessor;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/** 执行单次工具调用。工具异常返回给模型，回执存储失败由运行时终止执行。 */
@Component
@RequiredArgsConstructor
public final class ToolExecutor {
    private final ToolExecutionExceptionProcessor exceptionProcessor;
    private final AgentHooks hooks;
    private final List<ToolInterceptor> interceptors;

    public ToolExecutionResult invoke(AgentRunContext context, ToolCall call, ToolContext toolContext) {
        hooks.before(hook -> hook.beforeToolCall(context, call));
        ToolExecutionResult result = intercept(context, call, toolContext);
        hooks.after(hook -> hook.afterToolCall(context, call, result));
        return result;
    }

    private ToolExecutionResult intercept(AgentRunContext context, ToolCall call, ToolContext toolContext) {
        ToolCallback tool = context.tools().get(call.name());
        Function<ToolCall, ToolExecutionResult> chain = request -> {
            // 参数允许调整，实际执行的工具和回执关联始终以模型请求为准。
            String arguments = StringUtils.hasText(request.arguments()) ? request.arguments() : "{}";
            ToolCall input = new ToolCall(call.id(), call.type(), call.name(), arguments);
            return execute(tool, input, toolContext);
        };
        for (int i = interceptors.size() - 1; i >= 0; i--) {
            ToolInterceptor interceptor = interceptors.get(i);
            Function<ToolCall, ToolExecutionResult> next = chain;
            chain = request -> interceptor.interceptToolCall(context, request, next);
        }
        try {
            ToolExecutionResult result = chain.apply(call);
            if (result instanceof ToolReceiptResult received) {
                ToolResultPart receipt = received.receipt();
                return new ToolReceiptResult(new ToolResultPart(call.id(), call.name(), receipt.content(),
                        receipt.isError(), receipt.payload(), receipt.attributes()));
            }
            return result;
        } catch (RuntimeException failure) {
            return error(call, failure);
        }
    }

    private ToolExecutionResult execute(ToolCallback tool, ToolCall call, ToolContext context) {
        try {
            if (tool instanceof AbstractTool<?, ?> typed) return typed.invoke(call, context);
            String text = Objects.toString(tool.call(call.arguments(), context), "");
            return new ToolReceiptResult(ConversationTranscript.toolResult(call, text));
        } catch (ToolExecutionException failure) {
            return new ToolReceiptResult(ConversationTranscript.toolResult(call, exceptionProcessor.process(failure)));
        } catch (RuntimeException failure) {
            return error(call, failure);
        }
    }

    private ToolReceiptResult error(ToolCall call, RuntimeException failure) {
        String message = Objects.toString(failure.getMessage(), failure.getClass().getSimpleName());
        return new ToolReceiptResult(new ToolResultPart(call.id(), call.name(),
                List.of(TextPart.of("Error: " + message)), true, null, Map.of()));
    }
}
