package com.dataagent.app.workflow;

import com.dataagent.model.agent.AgentLoopState;
import com.dataagent.model.tool.AgentTool;
import com.dataagent.model.tool.StopBatchResult;
import com.dataagent.model.tool.ToolExecutionResult;
import com.dataagent.model.tool.ToolReceiptResult;
import com.dataagent.tool.ods.OdsQueryTool;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.chat.model.ToolContext;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DbtOdsStopInterceptorTest {

    private final DbtOdsStopInterceptor interceptor = new DbtOdsStopInterceptor();

    @Test
    void wrapsOdsSourceErrorsIntoStopBatchResultInsideDbtWorkflow() {
        AgentLoopState state = new AgentLoopState(List.of());
        ToolCall call = new ToolCall("c1", "function", OdsQueryTool.NAME, "{\"sql\":\"SHOW TABLES\"}");
        ToolContext dbtContext = new ToolContext(Map.of(AgentTool.WORKFLOW_NAME, DbtModelingWorkflow.NAME));

        for (String code : List.of("ODS_SOURCE_REQUIRED", "ODS_SOURCE_INVALID")) {
            ToolResultPart errorReceipt = new ToolResultPart("c1", OdsQueryTool.NAME,
                    List.of(TextPart.of(code)), true, null, Map.of("odsError", code));
            ToolExecutionResult result = interceptor.interceptToolCall(state, call, dbtContext,
                    request -> new ToolReceiptResult(errorReceipt));

            StopBatchResult stopped = assertInstanceOf(StopBatchResult.class, result);
            assertSame(errorReceipt, stopped.receipt());
            assertEquals(code, stopped.signal().stopCode());
            assertEquals("上游数据源不可用，本批后续操作已跳过", stopped.signal().skipReason());
            assertTrue(stopped.signal().disableRootTools());
        }
    }

    @Test
    void passesThroughOrdinaryOdsSqlErrorsAndCallsOutsideDbtWorkflow() {
        AgentLoopState state = new AgentLoopState(List.of());
        ToolCall call = new ToolCall("c1", "function", OdsQueryTool.NAME, "{\"sql\":\"SELECT 1\"}");
        ToolContext dbtContext = new ToolContext(Map.of(AgentTool.WORKFLOW_NAME, DbtModelingWorkflow.NAME));
        ToolContext chatContext = new ToolContext(Map.of());

        ToolReceiptResult sqlSyntax = new ToolReceiptResult(new ToolResultPart("c1", OdsQueryTool.NAME,
                List.of(TextPart.of("syntax error")), true, null, Map.of("odsError", "ODS_QUERY_FAILED")));
        assertSame(sqlSyntax, interceptor.interceptToolCall(state, call, dbtContext, request -> sqlSyntax));

        ToolReceiptResult sourceMissingOutsideDbt = new ToolReceiptResult(new ToolResultPart("c1", OdsQueryTool.NAME,
                List.of(TextPart.of("missing")), true, null, Map.of("odsError", "ODS_SOURCE_REQUIRED")));
        assertSame(sourceMissingOutsideDbt, interceptor.interceptToolCall(state, call, chatContext,
                request -> sourceMissingOutsideDbt));
    }
}
