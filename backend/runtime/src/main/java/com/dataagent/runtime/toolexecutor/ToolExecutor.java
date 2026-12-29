package com.dataagent.runtime.toolexecutor;

import com.dataagent.model.agent.AgentLoopState;
import com.dataagent.model.tool.AgentTool;
import com.dataagent.model.tool.StopBatchResult;
import com.dataagent.model.tool.ToolExecutionResult;
import com.dataagent.model.tool.ToolReceiptResult;
import com.dataagent.runtime.helper.ConversationTranscript;
import com.dataagent.runtime.hook.AgentHooks;
import com.dataagent.runtime.interceptor.ToolInterceptor;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.chat.model.ToolContext;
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

    public ToolExecutionResult invoke(AgentLoopState state, AgentTool tool, ToolCall call, ToolContext toolContext) {
        hooks.before(hook -> hook.beforeToolCall(state, call));
        ToolExecutionResult result = intercept(state, tool, call, toolContext);
        hooks.after(hook -> hook.afterToolCall(state, call, result));
        return result;
    }

    private ToolExecutionResult intercept(AgentLoopState state, AgentTool tool, ToolCall call, ToolContext toolContext) {
        Function<ToolCall, ToolExecutionResult> chain = request -> {
            // 参数允许调整，实际执行的工具和回执关联始终以模型请求为准。
            String arguments = StringUtils.hasText(request.arguments()) ? request.arguments() : "{}";
            ToolCall input = new ToolCall(call.id(), call.type(), call.name(), arguments);
            return execute(tool, input, toolContext);
        };
        for (int i = interceptors.size() - 1; i >= 0; i--) {
            ToolInterceptor interceptor = interceptors.get(i);
            Function<ToolCall, ToolExecutionResult> next = chain;
            chain = request -> interceptor.interceptToolCall(state, request, toolContext, next);
        }
        try {
            ToolExecutionResult result = chain.apply(call);
            if (result instanceof ToolReceiptResult received) {
                return new ToolReceiptResult(normalizeReceipt(call, received.receipt()));
            }
            if (result instanceof StopBatchResult stopped) {
                return new StopBatchResult(normalizeReceipt(call, stopped.receipt()), stopped.signal());
            }
            return result;
        } catch (RuntimeException failure) {
            return error(call, failure);
        }
    }

    private static ToolResultPart normalizeReceipt(ToolCall call, ToolResultPart receipt) {
        return new ToolResultPart(call.id(), call.name(), receipt.content(),
                receipt.isError(), receipt.payload(), receipt.attributes());
    }

    private ToolExecutionResult execute(AgentTool tool, ToolCall call, ToolContext context) {
        try {
            return tool.invoke(call, context);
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
