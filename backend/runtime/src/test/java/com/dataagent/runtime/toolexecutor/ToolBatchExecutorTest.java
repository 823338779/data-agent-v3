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
import com.dataagent.runtime.toolexecutor.ToolCallOutcome.CompletionStatus;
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
        List<String> lifecycleEvents = new ArrayList<>();
        ToolCallback firstTool = stubTool("first", (argumentsJson, ctx) -> {
            lifecycleEvents.add("call:first:" + argumentsJson + ":" + ctx.getContext().get(AgentRunContext.RUN_ID));
            return "res1";
        });
        ToolCallback secondTool = stubTool("second", (argumentsJson, ctx) -> {
            lifecycleEvents.add("call:second:" + argumentsJson);
            return "res2";
        });
        ToolInterceptor interceptor = new ToolInterceptor() {
            @Override
            public String getName() { return "recording"; }

            @Override
            public ToolResultPart interceptToolCall(ToolInvocation invocation, ToolCallHandler next) {
                lifecycleEvents.add("intercept:" + invocation.toolCall().name());
                return next.call(invocation);
            }
        };
        List<ToolResultPart> savedReceipts = new ArrayList<>();
        List<ToolCallOutcome> outcomes = new ArrayList<>();
        ToolCallLifecycle lifecycle = new ToolCallLifecycle(
                List.of(recordingListener(lifecycleEvents, outcomes)),
                exceptionProcessor,
                (receipt, durationMs) -> {
                    lifecycleEvents.add("save:" + receipt.id());
                    savedReceipts.add(receipt);
                });

        List<AssistantMessage.ToolCall> calls = List.of(
                new AssistantMessage.ToolCall("c1", "function", "first", "{\"a\":1}"),
                new AssistantMessage.ToolCall("c2", "function", "second", "{}"));
        Map<String, ToolCallback> toolsByName = toolMap(firstTool, secondTool);
        AgentRunContext context = new AgentRunContext("s1", "r1", "assistant", 1, 2, Map.of("tenant", "t1"));
        AgentState state = new AgentState(List.of());

        ToolBatchOutcome outcome = executor.executeBatch(calls, toolsByName, List.of(interceptor), context, state, lifecycle);

        ToolBatchOutcome.Completed completed = assertInstanceOf(ToolBatchOutcome.Completed.class, outcome);
        assertEquals(2, completed.completedReceipts().size());
        assertEquals("c1", completed.completedReceipts().get(0).id());
        assertFalse(completed.completedReceipts().get(0).isError());
        assertEquals("c2", completed.completedReceipts().get(1).id());
        assertEquals(savedReceipts, completed.completedReceipts());
        assertEquals(2, outcomes.size());
        assertEquals(CompletionStatus.RECEIPT_COMMITTED, outcomes.get(0).completionStatus());
        assertEquals(CompletionStatus.RECEIPT_COMMITTED, outcomes.get(1).completionStatus());
        assertEquals(List.of(
                "before:c1", "intercept:first", "call:first:{\"a\":1}:r1", "save:c1", "after:c1:RECEIPT_COMMITTED",
                "before:c2", "intercept:second", "call:second:{}", "save:c2", "after:c2:RECEIPT_COMMITTED"), lifecycleEvents);
    }

    @Test
    void pausesMidBatchOnAskUserPreservingPrefixFiringBeforeAndSkippingInterceptors() {
        List<String> lifecycleEvents = new ArrayList<>();
        AtomicBoolean secondToolExecuted = new AtomicBoolean(false);
        ToolCallback firstTool = stubTool("first", (argumentsJson, ctx) -> "ok1");
        ToolCallback secondTool = stubTool("second", (argumentsJson, ctx) -> {
            secondToolExecuted.set(true);
            return "ok2";
        });
        AskUserTool askUserTool = new AskUserTool();
        ToolInterceptor interceptor = new ToolInterceptor() {
            @Override
            public String getName() { return "guard"; }

            @Override
            public ToolResultPart interceptToolCall(ToolInvocation invocation, ToolCallHandler next) {
                lifecycleEvents.add("intercept:" + invocation.toolCall().name());
                return next.call(invocation);
            }
        };
        List<ToolResultPart> savedReceipts = new ArrayList<>();
        List<ToolCallOutcome> outcomes = new ArrayList<>();
        ToolCallLifecycle lifecycle = new ToolCallLifecycle(
                List.of(recordingListener(lifecycleEvents, outcomes)),
                exceptionProcessor,
                (receipt, durationMs) -> savedReceipts.add(receipt));

        List<AssistantMessage.ToolCall> calls = List.of(
                new AssistantMessage.ToolCall("c1", "function", "first", "{}"),
                new AssistantMessage.ToolCall("c2", "function", AskUserTool.NAME,
                        "{\"question\":\"选择哪个环境？\",\"options\":[\"dev\",\"prod\"]}"),
                new AssistantMessage.ToolCall("c3", "function", "second", "{}"));
        Map<String, ToolCallback> toolsByName = toolMap(firstTool, askUserTool, secondTool);
        AgentRunContext context = new AgentRunContext("s1", "r1", "assistant", 1, 2, Map.of());

        ToolBatchOutcome outcome = executor.executeBatch(
                calls, toolsByName, List.of(interceptor), context, new AgentState(List.of()), lifecycle);

        ToolBatchOutcome.AwaitingUserInput paused = assertInstanceOf(ToolBatchOutcome.AwaitingUserInput.class, outcome);
        assertEquals("c2", paused.call().id());
        assertEquals("c2", paused.pendingQuestion().toolCallId());
        assertEquals("选择哪个环境？", paused.pendingQuestion().questionText());
        assertEquals(List.of("dev", "prod"), paused.pendingQuestion().answerOptions());
        assertEquals(1, paused.completedReceipts().size());
        assertEquals("c1", paused.completedReceipts().get(0).id());
        assertEquals(1, savedReceipts.size());
        assertFalse(secondToolExecuted.get());
        assertEquals(List.of(
                "before:c1", "intercept:first", "after:c1:RECEIPT_COMMITTED",
                "before:c2"), lifecycleEvents);
    }

    @Test
    void handsOffOnStartWorkflowPreservingPrefixAndSkippingInterceptors() {
        List<String> lifecycleEvents = new ArrayList<>();
        AtomicBoolean trailingToolExecuted = new AtomicBoolean(false);
        ToolCallback firstTool = stubTool("first", (argumentsJson, ctx) -> "ok1");
        ToolCallback trailingTool = stubTool("trailing", (argumentsJson, ctx) -> {
            trailingToolExecuted.set(true);
            return "ok2";
        });
        StartWorkflowTool startWorkflowTool = new StartWorkflowTool(Map.of("dbt", "生成 dbt 模型"));
        ToolInterceptor interceptor = new ToolInterceptor() {
            @Override
            public String getName() { return "guard"; }

            @Override
            public ToolResultPart interceptToolCall(ToolInvocation invocation, ToolCallHandler next) {
                lifecycleEvents.add("intercept:" + invocation.toolCall().name());
                return next.call(invocation);
            }
        };
        List<ToolCallOutcome> outcomes = new ArrayList<>();
        ToolCallLifecycle lifecycle = new ToolCallLifecycle(
                List.of(recordingListener(lifecycleEvents, outcomes)),
                exceptionProcessor,
                (receipt, durationMs) -> {});

        List<AssistantMessage.ToolCall> calls = List.of(
                new AssistantMessage.ToolCall("c1", "function", "first", "{}"),
                new AssistantMessage.ToolCall("c2", "function", StartWorkflowTool.NAME,
                        "{\"workflow\":\"dbt\",\"request\":\"构建订单汇总表\"}"),
                new AssistantMessage.ToolCall("c3", "function", "trailing", "{}"));
        Map<String, ToolCallback> toolsByName = toolMap(firstTool, startWorkflowTool, trailingTool);
        AgentRunContext context = new AgentRunContext("s1", "r1", "assistant", 1, 2, Map.of());

        ToolBatchOutcome outcome = executor.executeBatch(
                calls, toolsByName, List.of(interceptor), context, new AgentState(List.of()), lifecycle);

        ToolBatchOutcome.WorkflowHandoff handoff = assertInstanceOf(ToolBatchOutcome.WorkflowHandoff.class, outcome);
        assertEquals("c2", handoff.call().id());
        assertEquals("dbt", handoff.workflowName());
        assertEquals("构建订单汇总表", handoff.confirmedRequest());
        assertEquals(1, handoff.completedReceipts().size());
        assertEquals("c1", handoff.completedReceipts().get(0).id());
        assertFalse(trailingToolExecuted.get());
        assertEquals(List.of(
                "before:c1", "intercept:first", "after:c1:RECEIPT_COMMITTED",
                "before:c2"), lifecycleEvents);
    }

    @Test
    void convertsInvalidControlToolArgumentsIntoErrorReceiptsAndContinuesBatch() {
        List<String> lifecycleEvents = new ArrayList<>();
        AskUserTool askUserTool = new AskUserTool();
        StartWorkflowTool startWorkflowTool = new StartWorkflowTool(Map.of("dbt", "生成 dbt 模型"));
        ToolCallback regularTool = stubTool("regular", (argumentsJson, ctx) -> "done");
        List<ToolResultPart> savedReceipts = new ArrayList<>();
        List<ToolCallOutcome> outcomes = new ArrayList<>();
        ToolCallLifecycle lifecycle = new ToolCallLifecycle(
                List.of(recordingListener(lifecycleEvents, outcomes)),
                exceptionProcessor,
                (receipt, durationMs) -> savedReceipts.add(receipt));

        List<AssistantMessage.ToolCall> calls = List.of(
                new AssistantMessage.ToolCall("c1", "function", AskUserTool.NAME, "{\"question\":\"   \"}"),
                new AssistantMessage.ToolCall("c2", "function", StartWorkflowTool.NAME, "{\"workflow\":\"unknown\",\"request\":\"x\"}"),
                new AssistantMessage.ToolCall("c3", "function", AskUserTool.NAME, "{invalid-json"),
                new AssistantMessage.ToolCall("c4", "function", "regular", "{}"));
        Map<String, ToolCallback> toolsByName = toolMap(askUserTool, startWorkflowTool, regularTool);
        AgentRunContext context = new AgentRunContext("s1", "r1", "assistant", 1, 2, Map.of());

        ToolBatchOutcome outcome = executor.executeBatch(
                calls, toolsByName, List.of(), context, new AgentState(List.of()), lifecycle);

        ToolBatchOutcome.Completed completed = assertInstanceOf(ToolBatchOutcome.Completed.class, outcome);
        assertEquals(4, completed.completedReceipts().size());
        assertTrue(completed.completedReceipts().get(0).isError());
        assertTrue(completed.completedReceipts().get(1).isError());
        assertTrue(completed.completedReceipts().get(2).isError());
        assertFalse(completed.completedReceipts().get(3).isError());
        assertEquals(4, savedReceipts.size());
        assertEquals(4, outcomes.size());
        assertEquals(CompletionStatus.RECEIPT_COMMITTED, outcomes.get(0).completionStatus());
        assertNotNull(outcomes.get(0).failure());
        assertEquals(CompletionStatus.RECEIPT_COMMITTED, outcomes.get(1).completionStatus());
        assertNotNull(outcomes.get(1).failure());
        assertEquals(CompletionStatus.RECEIPT_COMMITTED, outcomes.get(2).completionStatus());
        assertNotNull(outcomes.get(2).failure());
        assertEquals(CompletionStatus.RECEIPT_COMMITTED, outcomes.get(3).completionStatus());
    }

    @Test
    void skipsRemainingCallsAndRethrowsWhenReceiptStorageFails() {
        List<String> lifecycleEvents = new ArrayList<>();
        AtomicBoolean laterToolExecuted = new AtomicBoolean(false);
        ToolCallback firstTool = stubTool("first", (argumentsJson, ctx) -> "ok1");
        ToolCallback secondTool = stubTool("second", (argumentsJson, ctx) -> {
            laterToolExecuted.set(true);
            return "ok2";
        });
        ToolCallback thirdTool = stubTool("third", (argumentsJson, ctx) -> {
            laterToolExecuted.set(true);
            return "ok3";
        });
        RuntimeException storageFailure = new IllegalStateException("db down");
        List<ToolCallOutcome> outcomes = new ArrayList<>();
        ToolCallLifecycle lifecycle = new ToolCallLifecycle(
                List.of(recordingListener(lifecycleEvents, outcomes)),
                exceptionProcessor,
                (receipt, durationMs) -> {
                    throw storageFailure;
                });

        List<AssistantMessage.ToolCall> calls = List.of(
                new AssistantMessage.ToolCall("c1", "function", "first", "{}"),
                new AssistantMessage.ToolCall("c2", "function", "second", "{}"),
                new AssistantMessage.ToolCall("c3", "function", "third", "{}"));
        Map<String, ToolCallback> toolsByName = toolMap(firstTool, secondTool, thirdTool);
        AgentRunContext context = new AgentRunContext("s1", "r1", "assistant", 1, 2, Map.of());

        RuntimeException thrown = assertThrows(RuntimeException.class,
                () -> executor.executeBatch(calls, toolsByName, List.of(), context, new AgentState(List.of()), lifecycle));

        assertEquals(storageFailure, thrown);
        assertFalse(laterToolExecuted.get());
        assertEquals(3, outcomes.size());
        assertEquals(CompletionStatus.RECEIPT_WRITE_FAILED, outcomes.get(0).completionStatus());
        assertEquals(storageFailure, outcomes.get(0).failure());
        assertEquals("c2", outcomes.get(1).invocation().toolCall().id());
        assertEquals(CompletionStatus.SKIPPED_BEFORE_EXECUTION, outcomes.get(1).completionStatus());
        assertEquals(storageFailure, outcomes.get(1).failure());
        assertEquals("c3", outcomes.get(2).invocation().toolCall().id());
        assertEquals(CompletionStatus.SKIPPED_BEFORE_EXECUTION, outcomes.get(2).completionStatus());
        assertEquals(storageFailure, outcomes.get(2).failure());
    }

    @FunctionalInterface
    private interface ToolHandler {
        String handle(String argumentsJson, ToolContext context);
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
        Map<String, ToolCallback> toolsByName = new LinkedHashMap<>();
        for (ToolCallback callback : callbacks) {
            toolsByName.put(callback.getToolDefinition().name(), callback);
        }
        return toolsByName;
    }

    private static ToolCallLifecycleListener recordingListener(List<String> lifecycleEvents, List<ToolCallOutcome> outcomes) {
        return new ToolCallLifecycleListener() {
            @Override
            public void beforeToolCall(ToolInvocation invocation) {
                lifecycleEvents.add("before:" + invocation.toolCall().id());
            }

            @Override
            public void afterToolCall(ToolCallOutcome outcome) {
                outcomes.add(outcome);
                lifecycleEvents.add("after:" + outcome.invocation().toolCall().id() + ":" + outcome.completionStatus());
            }
        };
    }
}
