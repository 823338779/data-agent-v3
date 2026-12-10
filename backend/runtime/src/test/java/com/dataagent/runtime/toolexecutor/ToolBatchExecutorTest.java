package com.dataagent.runtime.toolexecutor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import com.dataagent.model.agent.AgentRunContext;
import com.dataagent.runtime.agent.AgentState;
import com.dataagent.runtime.interceptor.ToolCallHandler;
import com.dataagent.runtime.interceptor.ToolInterceptor;
import com.dataagent.runtime.toolexecutor.ToolCallOutcome.Status;
import com.dataagent.tool.chat.AskUserTool;
import com.dataagent.tool.workflow.StartWorkflowTool;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.execution.DefaultToolExecutionExceptionProcessor;
import org.springframework.ai.tool.execution.ToolExecutionExceptionProcessor;

class ToolBatchExecutorTest {

    private final ToolBatchExecutor executor = new ToolBatchExecutor();
    private final ToolExecutionExceptionProcessor exceptionProcessor =
            DefaultToolExecutionExceptionProcessor.builder().alwaysThrow(false).build();

    @Test
    void executesRegularToolsInOrderWithInterceptorsAndCommitsReceipts() {
        List<String> events = new ArrayList<>();
        ToolCallback firstTool = stubTool("first", (input, ctx) -> {
            events.add("call:first:" + input + ":" + ctx.getContext().get(AgentRunContext.RUN_ID));
            return "res1";
        });
        ToolCallback secondTool = stubTool("second", (input, ctx) -> {
            events.add("call:second:" + input);
            return "res2";
        });
        ToolInterceptor interceptor = new ToolInterceptor() {
            @Override
            public String getName() { return "recording"; }

            @Override
            public ToolResultPart interceptToolCall(ToolInvocation invocation, ToolCallHandler next) {
                events.add("intercept:" + invocation.call().name());
                return next.call(invocation);
            }
        };
        List<ToolResultPart> savedReceipts = new ArrayList<>();
        List<ToolCallOutcome> outcomes = new ArrayList<>();
        ToolCallLifecycle lifecycle = new ToolCallLifecycle(
                List.of(recordingListener(events, outcomes)),
                exceptionProcessor,
                (receipt, durationMs) -> {
                    events.add("save:" + receipt.id());
                    savedReceipts.add(receipt);
                });

        List<AssistantMessage.ToolCall> calls = List.of(
                new AssistantMessage.ToolCall("c1", "function", "first", "{\"a\":1}"),
                new AssistantMessage.ToolCall("c2", "function", "second", "{}"));
        Map<String, ToolCallback> tools = toolMap(firstTool, secondTool);
        AgentRunContext context = new AgentRunContext("s1", "r1", "assistant", 1, 2, Map.of("tenant", "t1"));
        AgentState state = new AgentState(List.of());

        ToolBatchOutcome outcome = executor.executeBatch(calls, tools, List.of(interceptor), context, state, lifecycle);

        ToolBatchOutcome.Completed completed = assertInstanceOf(ToolBatchOutcome.Completed.class, outcome);
        assertEquals(2, completed.receipts().size());
        assertEquals("c1", completed.receipts().get(0).id());
        assertFalse(completed.receipts().get(0).isError());
        assertEquals("c2", completed.receipts().get(1).id());
        assertEquals(savedReceipts, completed.receipts());
        assertEquals(2, outcomes.size());
        assertEquals(Status.RECEIPT_COMMITTED, outcomes.get(0).status());
        assertEquals(Status.RECEIPT_COMMITTED, outcomes.get(1).status());
        assertEquals(List.of(
                "before:c1", "intercept:first", "call:first:{\"a\":1}:r1", "save:c1", "after:c1:RECEIPT_COMMITTED",
                "before:c2", "intercept:second", "call:second:{}", "save:c2", "after:c2:RECEIPT_COMMITTED"), events);
    }

    @Test
    void pausesMidBatchOnAskUserPreservingPrefixFiringBeforeAndSkippingInterceptors() {
        List<String> events = new ArrayList<>();
        AtomicBoolean secondToolExecuted = new AtomicBoolean(false);
        ToolCallback firstTool = stubTool("first", (input, ctx) -> "ok1");
        ToolCallback secondTool = stubTool("second", (input, ctx) -> {
            secondToolExecuted.set(true);
            return "ok2";
        });
        AskUserTool askUserTool = new AskUserTool();
        ToolInterceptor interceptor = new ToolInterceptor() {
            @Override
            public String getName() { return "guard"; }

            @Override
            public ToolResultPart interceptToolCall(ToolInvocation invocation, ToolCallHandler next) {
                events.add("intercept:" + invocation.call().name());
                return next.call(invocation);
            }
        };
        List<ToolResultPart> savedReceipts = new ArrayList<>();
        List<ToolCallOutcome> outcomes = new ArrayList<>();
        ToolCallLifecycle lifecycle = new ToolCallLifecycle(
                List.of(recordingListener(events, outcomes)),
                exceptionProcessor,
                (receipt, durationMs) -> savedReceipts.add(receipt));

        List<AssistantMessage.ToolCall> calls = List.of(
                new AssistantMessage.ToolCall("c1", "function", "first", "{}"),
                new AssistantMessage.ToolCall("c2", "function", AskUserTool.NAME,
                        "{\"question\":\"选择哪个环境？\",\"options\":[\"dev\",\"prod\"]}"),
                new AssistantMessage.ToolCall("c3", "function", "second", "{}"));
        Map<String, ToolCallback> tools = toolMap(firstTool, askUserTool, secondTool);
        AgentRunContext context = new AgentRunContext("s1", "r1", "assistant", 1, 2, Map.of());

        ToolBatchOutcome outcome = executor.executeBatch(
                calls, tools, List.of(interceptor), context, new AgentState(List.of()), lifecycle);

        ToolBatchOutcome.NeedUserInput paused = assertInstanceOf(ToolBatchOutcome.NeedUserInput.class, outcome);
        assertEquals("c2", paused.call().id());
        assertEquals("c2", paused.question().toolCallId());
        assertEquals("选择哪个环境？", paused.question().questionText());
        assertEquals(List.of("dev", "prod"), paused.question().answerOptions());
        assertEquals(1, paused.completedReceipts().size());
        assertEquals("c1", paused.completedReceipts().get(0).id());
        assertEquals(1, savedReceipts.size());
        assertFalse(secondToolExecuted.get());
        assertEquals(List.of(
                "before:c1", "intercept:first", "after:c1:RECEIPT_COMMITTED",
                "before:c2"), events);
    }

    @Test
    void handsOffOnStartWorkflowPreservingPrefixAndSkippingInterceptors() {
        List<String> events = new ArrayList<>();
        AtomicBoolean trailingToolExecuted = new AtomicBoolean(false);
        ToolCallback firstTool = stubTool("first", (input, ctx) -> "ok1");
        ToolCallback trailingTool = stubTool("trailing", (input, ctx) -> {
            trailingToolExecuted.set(true);
            return "ok2";
        });
        StartWorkflowTool startWorkflowTool = new StartWorkflowTool(Map.of("dbt", "生成 dbt 模型"));
        ToolInterceptor interceptor = new ToolInterceptor() {
            @Override
            public String getName() { return "guard"; }

            @Override
            public ToolResultPart interceptToolCall(ToolInvocation invocation, ToolCallHandler next) {
                events.add("intercept:" + invocation.call().name());
                return next.call(invocation);
            }
        };
        List<ToolCallOutcome> outcomes = new ArrayList<>();
        ToolCallLifecycle lifecycle = new ToolCallLifecycle(
                List.of(recordingListener(events, outcomes)),
                exceptionProcessor,
                (receipt, durationMs) -> {});

        List<AssistantMessage.ToolCall> calls = List.of(
                new AssistantMessage.ToolCall("c1", "function", "first", "{}"),
                new AssistantMessage.ToolCall("c2", "function", StartWorkflowTool.NAME,
                        "{\"workflow\":\"dbt\",\"request\":\"构建订单汇总表\"}"),
                new AssistantMessage.ToolCall("c3", "function", "trailing", "{}"));
        Map<String, ToolCallback> tools = toolMap(firstTool, startWorkflowTool, trailingTool);
        AgentRunContext context = new AgentRunContext("s1", "r1", "assistant", 1, 2, Map.of());

        ToolBatchOutcome outcome = executor.executeBatch(
                calls, tools, List.of(interceptor), context, new AgentState(List.of()), lifecycle);

        ToolBatchOutcome.StartWorkflow handoff = assertInstanceOf(ToolBatchOutcome.StartWorkflow.class, outcome);
        assertEquals("c2", handoff.call().id());
        assertEquals("dbt", handoff.workflowName());
        assertEquals("构建订单汇总表", handoff.confirmedRequest());
        assertEquals(1, handoff.completedReceipts().size());
        assertEquals("c1", handoff.completedReceipts().get(0).id());
        assertFalse(trailingToolExecuted.get());
        assertEquals(List.of(
                "before:c1", "intercept:first", "after:c1:RECEIPT_COMMITTED",
                "before:c2"), events);
    }

    @Test
    void convertsInvalidControlToolArgumentsIntoErrorReceiptsAndContinuesBatch() {
        List<String> events = new ArrayList<>();
        AskUserTool askUserTool = new AskUserTool();
        StartWorkflowTool startWorkflowTool = new StartWorkflowTool(Map.of("dbt", "生成 dbt 模型"));
        ToolCallback regularTool = stubTool("regular", (input, ctx) -> "done");
        List<ToolResultPart> savedReceipts = new ArrayList<>();
        List<ToolCallOutcome> outcomes = new ArrayList<>();
        ToolCallLifecycle lifecycle = new ToolCallLifecycle(
                List.of(recordingListener(events, outcomes)),
                exceptionProcessor,
                (receipt, durationMs) -> savedReceipts.add(receipt));

        List<AssistantMessage.ToolCall> calls = List.of(
                new AssistantMessage.ToolCall("c1", "function", AskUserTool.NAME, "{\"question\":\"   \"}"),
                new AssistantMessage.ToolCall("c2", "function", StartWorkflowTool.NAME, "{\"workflow\":\"unknown\",\"request\":\"x\"}"),
                new AssistantMessage.ToolCall("c3", "function", AskUserTool.NAME, "{invalid-json"),
                new AssistantMessage.ToolCall("c4", "function", "regular", "{}"));
        Map<String, ToolCallback> tools = toolMap(askUserTool, startWorkflowTool, regularTool);
        AgentRunContext context = new AgentRunContext("s1", "r1", "assistant", 1, 2, Map.of());

        ToolBatchOutcome outcome = executor.executeBatch(
                calls, tools, List.of(), context, new AgentState(List.of()), lifecycle);

        ToolBatchOutcome.Completed completed = assertInstanceOf(ToolBatchOutcome.Completed.class, outcome);
        assertEquals(4, completed.receipts().size());
        assertTrue(completed.receipts().get(0).isError());
        assertTrue(completed.receipts().get(1).isError());
        assertTrue(completed.receipts().get(2).isError());
        assertFalse(completed.receipts().get(3).isError());
        assertEquals(4, savedReceipts.size());
        assertEquals(4, outcomes.size());
        assertEquals(Status.RECEIPT_COMMITTED, outcomes.get(0).status());
        assertNotNull(outcomes.get(0).failure());
        assertEquals(Status.RECEIPT_COMMITTED, outcomes.get(1).status());
        assertNotNull(outcomes.get(1).failure());
        assertEquals(Status.RECEIPT_COMMITTED, outcomes.get(2).status());
        assertNotNull(outcomes.get(2).failure());
        assertEquals(Status.RECEIPT_COMMITTED, outcomes.get(3).status());
    }

    @Test
    void skipsRemainingCallsAndRethrowsWhenReceiptStorageFails() {
        List<String> events = new ArrayList<>();
        AtomicBoolean laterToolExecuted = new AtomicBoolean(false);
        ToolCallback firstTool = stubTool("first", (input, ctx) -> "ok1");
        ToolCallback secondTool = stubTool("second", (input, ctx) -> {
            laterToolExecuted.set(true);
            return "ok2";
        });
        ToolCallback thirdTool = stubTool("third", (input, ctx) -> {
            laterToolExecuted.set(true);
            return "ok3";
        });
        RuntimeException storageFailure = new IllegalStateException("db down");
        List<ToolCallOutcome> outcomes = new ArrayList<>();
        ToolCallLifecycle lifecycle = new ToolCallLifecycle(
                List.of(recordingListener(events, outcomes)),
                exceptionProcessor,
                (receipt, durationMs) -> {
                    throw storageFailure;
                });

        List<AssistantMessage.ToolCall> calls = List.of(
                new AssistantMessage.ToolCall("c1", "function", "first", "{}"),
                new AssistantMessage.ToolCall("c2", "function", "second", "{}"),
                new AssistantMessage.ToolCall("c3", "function", "third", "{}"));
        Map<String, ToolCallback> tools = toolMap(firstTool, secondTool, thirdTool);
        AgentRunContext context = new AgentRunContext("s1", "r1", "assistant", 1, 2, Map.of());

        RuntimeException thrown = assertThrows(RuntimeException.class,
                () -> executor.executeBatch(calls, tools, List.of(), context, new AgentState(List.of()), lifecycle));

        assertEquals(storageFailure, thrown);
        assertFalse(laterToolExecuted.get());
        assertEquals(3, outcomes.size());
        assertEquals(Status.RECEIPT_WRITE_FAILED, outcomes.get(0).status());
        assertEquals(storageFailure, outcomes.get(0).failure());
        assertEquals("c2", outcomes.get(1).invocation().call().id());
        assertEquals(Status.SKIPPED_BEFORE_EXECUTION, outcomes.get(1).status());
        assertEquals(storageFailure, outcomes.get(1).failure());
        assertEquals("c3", outcomes.get(2).invocation().call().id());
        assertEquals(Status.SKIPPED_BEFORE_EXECUTION, outcomes.get(2).status());
        assertEquals(storageFailure, outcomes.get(2).failure());
    }

    @FunctionalInterface
    private interface ToolHandler {
        String handle(String input, ToolContext context);
    }

    private static ToolCallback stubTool(String name, ToolHandler handler) {
        ToolDefinition definition = DefaultToolDefinition.builder()
                .name(name)
                .description("stub " + name)
                .inputSchema("{}")
                .build();
        return new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() { return definition; }

            @Override
            public String call(String toolInput) { return handler.handle(toolInput, new ToolContext(Map.of())); }

            @Override
            public String call(String toolInput, ToolContext toolContext) {
                return handler.handle(toolInput, toolContext);
            }
        };
    }

    private static Map<String, ToolCallback> toolMap(ToolCallback... callbacks) {
        Map<String, ToolCallback> map = new LinkedHashMap<>();
        for (ToolCallback callback : callbacks) {
            map.put(callback.getToolDefinition().name(), callback);
        }
        return map;
    }

    private static ToolCallLifecycleListener recordingListener(List<String> events, List<ToolCallOutcome> outcomes) {
        return new ToolCallLifecycleListener() {
            @Override
            public void beforeToolCall(ToolInvocation invocation) {
                events.add("before:" + invocation.call().id());
            }

            @Override
            public void afterToolCall(ToolCallOutcome outcome) {
                outcomes.add(outcome);
                events.add("after:" + outcome.invocation().call().id() + ":" + outcome.status());
            }
        };
    }
}
