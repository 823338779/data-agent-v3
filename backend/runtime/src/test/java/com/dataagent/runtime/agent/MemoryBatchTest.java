package com.dataagent.runtime.agent;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.chat.AdmittedRun;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.QuestionReply;
import com.dataagent.model.chat.UserAnswer;
import com.dataagent.model.persistence.CheckpointState;
import com.dataagent.model.persistence.ConversationRunStatus;
import com.dataagent.model.persistence.RunStartContext;
import com.dataagent.model.tool.AgentTool;
import com.dataagent.model.workflow.WorkflowBinding;
import com.dataagent.runtime.helper.ConversationTranscript;
import com.dataagent.runtime.hook.AgentHooks;
import com.dataagent.runtime.prompt.MemoryContextHook;
import com.dataagent.runtime.toolexecutor.ToolExecutor;
import com.dataagent.runtime.workflow.WorkflowGraph;
import com.dataagent.runtime.workflow.WorkflowRunner;
import com.dataagent.tool.chat.AskUserTool;
import com.dataagent.tool.memory.MemoryDeleteTool;
import com.dataagent.tool.memory.MemorySearchTool;
import com.dataagent.tool.memory.MemoryTool;
import com.dataagent.tool.memory.MemoryUpsertTool;
import com.dataagent.tool.workflow.StartWorkflowTool;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.execution.DefaultToolExecutionExceptionProcessor;
import reactor.core.publisher.Flux;

import static org.junit.jupiter.api.Assertions.*;

class MemoryBatchTest {
    private final AccountIdentity identity = new AccountIdentity(UUID.randomUUID());
    private final ScriptedChatModel model = new ScriptedChatModel();
    private final RecordingConversationStore store = new RecordingConversationStore();
    private final FixedUserMemoryService userMemoryService = new FixedUserMemoryService();
    private final UUID x = UUID.randomUUID();
    private final UUID y = UUID.randomUUID();
    private final ToolCall search = new ToolCall("search", "function", "memory_search", "{\"tags\":[\"偏好\"]}");
    private final ToolCall update = update("update", x);
    private final ToolCall delete = new ToolCall("delete", "function", "memory_delete", "{\"id\":\"" + x + "\"}");
    private final AgentHooks hooks = new AgentHooks(List.of(new MemoryContextHook(userMemoryService)));
    private final ReactAgent agent = new ReactAgent("assistant", "规则", new ModelStreamCaller(model, List.of()),
            hooks, new ToolExecutor(new DefaultToolExecutionExceptionProcessor(false), hooks, List.of()), this::tools);
    private String excluded;

    private Stream<AgentTool> tools() {
        return Stream.<AgentTool>of(new MemorySearchTool(userMemoryService), new MemoryUpsertTool(userMemoryService),
                        new MemoryDeleteTool(userMemoryService), new NamedStubToolCallback("echo"), new AskUserTool(),
                        new StartWorkflowTool(Map.of("demo", "演示")))
                .filter(tool -> !tool.getToolDefinition().name().equals(excluded));
    }

    private ToolCall update(String callId, UUID id) {
        return new ToolCall(callId, "function", "memory_upsert",
                "{\"id\":\"" + id + "\",\"content\":\"新内容\",\"tags\":[\"偏好\"]}");
    }

    private void chat(String runId, QuestionReply reply) {
        RunStartContext start = new RunStartContext(runId, store.checkpoint == null ? CheckpointState.empty() : store.checkpoint,
                store.checkpoint != null, null);
        ChatRuntime runtime = new ChatRuntime(Optional.of(agent), store, new WorkflowRunner(store, List.of()));
        runtime.run(identity, "s", reply == null ? "开始" : "按钮文字", reply, new AdmittedRun(Map.of(), start), event -> {});
    }

    private void start(ToolCall... calls) {
        model.reply(AssistantMessage.builder().toolCalls(List.of(calls)).build());
        chat("r1", null);
    }

    private PendingQuestion pending() {
        return store.checkpoint.executionState().pendingQuestion();
    }

    private void decide(String runId, String action, ToolResultPart receipt) {
        store.memoryReceipts.add(receipt);
        chat(runId, new QuestionReply(pending().toolCallId(), action, pending().confirmationId()));
    }

    private List<ToolResultPart> results() {
        return model.requests.get(model.requests.size() - 1).getInstructions().stream().filter(ToolResponseMessage.class::isInstance)
                .map(ToolResponseMessage.class::cast).findFirst().orElseThrow().getResults();
    }

    @Test
    void pausesTwiceWithoutReplayingPrefix() {
        start(search, update, delete);
        PendingQuestion first = pending();
        assertTrue(store.decisions.isEmpty());
        assertFalse(store.answer.getText().contains("是否修改"));
        assertFalse(store.answer.hasToolCalls());
        decide("r2", "confirmMemoryUpdate", ConversationTranscript.toolResult(update, "updated"));
        PendingQuestion second = pending();
        assertEquals(1, store.decisions.size());
        assertNotEquals(first.confirmationId(), second.confirmationId());
        model.reply(new AssistantMessage("完成"));
        decide("r3", "cancelMemory", ConversationTranscript.toolResult(delete, "cancelled"));
        assertEquals(1, userMemoryService.searchCount);
        assertEquals(List.of("search", "update", "delete"), results().stream().map(ToolResultPart::id).toList());
        assertEquals(List.of("memory_search", "memory_upsert", "memory_delete"),
                results().stream().map(ToolResultPart::name).toList());
        assertEquals("updated", results().get(1).toToolResponse().responseData());
        assertEquals("cancelled", results().get(2).toToolResponse().responseData());
        assertEquals(List.of("assistant/1/1", "search/2/1/r1/1", "finish/3/1", "update/1/0/r1/1",
                "finish/2/0", "delete/1/0/r1/1", "finish/2/1"), store.writes);
    }

    @Test
    void conflictSurvivesAnotherPause() {
        ToolCall other = update("other", y);
        start(update, other, delete, search);
        decide("r2", "confirmMemoryUpdate", ConversationTranscript.toolResult(update, "conflict")
                .withAttributes(Map.of("memory.conflictId", x.toString())));
        assertEquals("other", pending().toolCallId());
        model.reply(new AssistantMessage("完成"));
        decide("r3", "confirmMemoryUpdate", ConversationTranscript.toolResult(other, "updated"));
        assertNull(pending());
        assertEquals(1, userMemoryService.searchCount);
        assertEquals("true", results().get(2).attributes().get(ConversationTranscript.TOOL_SKIPPED));
        model.reply(AssistantMessage.builder().toolCalls(List.of(search, update)).build());
        chat("r4", null);
        assertEquals("update", pending().toolCallId());
        assertEquals(2, userMemoryService.searchCount);
    }

    @Test
    void checksScopeBeforeResolving() {
        start(update);
        excluded = "memory_upsert";
        decide("r2", "confirmMemoryUpdate", ConversationTranscript.toolResult(update, "updated"));
        assertEquals(ConversationRunStatus.FAILED, store.status);
        assertTrue(store.decisions.isEmpty());
    }

    @Test
    void checksTailBeforeResolving() {
        start(update, new ToolCall("echo", "function", "echo", "{}"));
        excluded = "echo";
        decide("r2", "confirmMemoryUpdate", ConversationTranscript.toolResult(update, "updated"));
        assertEquals(ConversationRunStatus.FAILED, store.status);
        assertTrue(store.decisions.isEmpty());
    }

    @Test
    void modelFailureDoesNotRepeatDecision() {
        start(delete);
        model.replies.add(Flux.error(new IllegalStateException("模型失败")));
        decide("r2", "confirmMemoryDelete", ConversationTranscript.toolResult(delete, "deleted"));
        assertEquals(ConversationRunStatus.FAILED, store.status);
        assertEquals(1, store.decisions.size());
        assertEquals(1, store.writes.stream().filter(write -> write.startsWith("delete/")).count());
    }

    @Test
    void allNodesStayReadOnlyAfterResume() {
        WorkflowGraph graph = new WorkflowGraph("demo", 1);
        ReactAgent planner = agent.forNode("planner");
        ReactAgent developer = agent.forNode("developer", AskUserTool.NAME);
        graph.addNode("plan", context -> context.runAgent(planner, "规划 {request}", "plan"));
        graph.addNode("develop", context -> context.runAgent(developer, "开发 {plan}", "result"));
        graph.addEdge(WorkflowGraph.START, "plan");
        graph.addEdge("plan", "develop");
        graph.addEdge("develop", WorkflowGraph.END);
        ChatRuntime runtime = new ChatRuntime(Optional.of(agent), store, new WorkflowRunner(store, List.of(graph)));
        ToolCall handoff = new ToolCall("start", "function", StartWorkflowTool.NAME,
                "{\"workflow\":\"demo\",\"request\":\"开发\"}");
        ToolCall ask = new ToolCall("ask", "function", AskUserTool.NAME, "{\"question\":\"继续吗？\"}");
        model.reply(AssistantMessage.builder().toolCalls(List.of(handoff)).build());
        model.reply(AssistantMessage.builder().toolCalls(List.of(search, ask, update)).build());
        runtime.run(identity, "s", "开发", null, new AdmittedRun(Map.of(),
                new RunStartContext("r1", CheckpointState.empty(), false, null)), event -> {});
        assertEquals("ask", store.workflow.pendingQuestion().toolCallId());
        UserAnswer answer = new UserAnswer(new QuestionReply("ask", null), "继续", "2026-12-13T01:00:00Z");
        WorkflowBinding claimed = new WorkflowBinding("workflow", 2, store.workflow.withAnswer(answer));
        model.reply(new AssistantMessage("计划"));
        model.reply(AssistantMessage.builder().toolCalls(List.of(delete, search)).build());
        model.reply(new AssistantMessage("完成"));
        runtime.run(identity, "s", "继续", answer.questionReply(), new AdmittedRun(Map.of(),
                new RunStartContext("r2", store.checkpoint, true, claimed)), event -> {});
        assertEquals("完成", store.answer.getText());
        assertEquals(2, userMemoryService.searchCount);
        assertTrue(store.decisions.isEmpty());
        for (int index = 1; index <= 4; index++) {
            assertEquals(List.of("memory_search"), memoryTools(index));
        }
        for (int index : List.of(2, 4)) {
            ToolResponseMessage response = model.requests.get(index).getInstructions().stream()
                    .filter(ToolResponseMessage.class::isInstance).map(ToolResponseMessage.class::cast).findFirst().orElseThrow();
            assertTrue(response.getResults().stream().anyMatch(receipt -> receipt.isError()
                    && receipt.toToolResponse().responseData().contains("工作流只能查询长期记忆")));
        }
        model.reply(AssistantMessage.builder().toolCalls(List.of(update)).build());
        chat("r3", null);
        assertEquals(List.of("memory_search", "memory_upsert", "memory_delete"), memoryTools(5));
        assertEquals("update", pending().toolCallId());
    }

    private List<String> memoryTools(int index) {
        ToolCallingChatOptions options = (ToolCallingChatOptions) model.requests.get(index).getOptions();
        List<ToolCallback> tools = options.getToolCallbacks().stream().filter(MemoryTool.class::isInstance).toList();
        for (ToolCallback tool : tools) {
            assertTrue(tool.getToolDefinition().description().contains("[\"偏好\"]"));
        }
        return tools.stream().map(tool -> tool.getToolDefinition().name()).toList();
    }
}
