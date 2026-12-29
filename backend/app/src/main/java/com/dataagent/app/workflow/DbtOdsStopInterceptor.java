package com.dataagent.app.workflow;

import com.dataagent.model.agent.AgentLoopState;
import com.dataagent.model.tool.AgentTool;
import com.dataagent.model.tool.BatchStopSignal;
import com.dataagent.model.tool.StopBatchResult;
import com.dataagent.model.tool.ToolExecutionResult;
import com.dataagent.model.tool.ToolReceiptResult;
import com.dataagent.runtime.interceptor.ToolInterceptor;
import com.dataagent.tool.ods.OdsQueryTool;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.stereotype.Component;

/** dbt 建模工作流内遇到 ODS 数据源缺失或失效时，将错误回执升级为通用批次中止信号。 */
@Component
public final class DbtOdsStopInterceptor implements ToolInterceptor {
    private static final String SKIP_REASON = "上游数据源不可用，本批后续操作已跳过";

    @Override
    public ToolExecutionResult interceptToolCall(AgentLoopState state, ToolCall call, ToolContext toolContext,
            java.util.function.Function<ToolCall, ToolExecutionResult> next) {
        ToolExecutionResult result = next.apply(call);
        if (!DbtModelingWorkflow.NAME.equals(toolContext.getContext().get(AgentTool.WORKFLOW_NAME))
                || !OdsQueryTool.NAME.equals(call.name())
                || !(result instanceof ToolReceiptResult received)) {
            return result;
        }
        ToolResultPart receipt = received.receipt();
        if (!receipt.isError()) {
            return result;
        }
        String code = receipt.attributes().get("odsError");
        if ("ODS_SOURCE_REQUIRED".equals(code) || "ODS_SOURCE_INVALID".equals(code)) {
            return new StopBatchResult(receipt, new BatchStopSignal(code, SKIP_REASON, true));
        }
        return result;
    }
}
