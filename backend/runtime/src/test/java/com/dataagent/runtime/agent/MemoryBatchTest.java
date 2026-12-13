package com.dataagent.runtime.agent;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.chat.AdmittedRun;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.PendingToolBatch;
import com.dataagent.model.chat.QuestionReply;
import com.dataagent.model.chat.UserAnswer;
import com.dataagent.model.memory.MemoryChange;
import com.dataagent.model.memory.MemoryItem;
import com.dataagent.model.memory.MemorySnapshot;
import com.dataagent.model.persistence.AgentExecutionState;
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
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;

class MemoryBatchTest {
    private final AccountIdentity identity = new AccountIdentity(UUID.randomUUID());
    private final ScriptedChatModel model = new ScriptedChatModel();
    private final RecordingConversationStore store = new RecordingConversationStore();
    private final FixedUserMemoryService userMemoryService = new FixedUserMemoryService();
    private final UUID x = UUID.randomUUID();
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

    private void restoreLegacyUpdate(ToolCall... calls) {
        AssistantMessage message = AssistantMessage.builder().toolCalls(List.of(calls)).build();
        PendingQuestion question = new PendingQuestion(update.id(), "是否修改？", List.of(), "memory",
                List.of("confirmMemoryUpdate", "cancelMemory"), false, "old-confirmation");
        MemorySnapshot before = userMemoryService.find(identity.userId(), x).orElseThrow();
        MemoryChange change = new MemoryChange("update", before, new MemoryItem(x, "新内容", List.of("偏好")));
        PendingToolBatch batch = new PendingToolBatch(question, List.of(),
                message.getToolCalls().stream().map(ToolCall::name).toList(), "r1", 1, change);
        store.checkpoint = new CheckpointState(new AgentExecutionState(List.of(message), batch), Map.of());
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
    void writesAreOrdinaryCallsWithoutAPendingQuestion() {
        model.reply(AssistantMessage.builder().toolCalls(List.of(search, update, delete)).build());
        model.reply(new AssistantMessage("完成"));
        chat("r1", null);
        assertEquals(ConversationRunStatus.COMPLETED, store.status);
        assertNull(pending());
        assertTrue(store.decisions.isEmpty());
        assertEquals(1, userMemoryService.searchCount);
        assertEquals(1, userMemoryService.updateCount);
        assertEquals(1, userMemoryService.deleteCount);
        assertEquals(List.of("memory_search", "memory_upsert", "memory_delete"),
                results().stream().map(ToolResultPart::name).toList());
        assertTrue(results().stream().noneMatch(ToolResultPart::isError));
    }

    @Test
    void legacyDecisionDoesNotExecuteOtherQueuedWrites() {
        ToolCall ask = new ToolCall("ask", "function", "ask_user", "{\"question\":\"继续吗？\"}");
        restoreLegacyUpdate(update, ask, delete, search);
        decide("r2", "confirmMemoryUpdate", ConversationTranscript.toolResult(update, "updated"));
        assertEquals("ask", pending().toolCallId());
        model.reply(new AssistantMessage("完成"));
        chat("r3", new QuestionReply("ask", null));
        assertNull(pending());
        assertEquals(1, store.decisions.size());
        assertEquals(0, userMemoryService.deleteCount);
        assertEquals(1, userMemoryService.searchCount);
        assertEquals("true", results().get(2).attributes().get(ConversationTranscript.TOOL_SKIPPED));
    }

    @Test
    void checksScopeBeforeResolving() {
        restoreLegacyUpdate(update);
        excluded = "memory_upsert";
        decide("r2", "confirmMemoryUpdate", ConversationTranscript.toolResult(update, "updated"));
        assertEquals(ConversationRunStatus.FAILED, store.status);
        assertTrue(store.decisions.isEmpty());
    }

    @Test
    void checksTailBeforeResolving() {
        restoreLegacyUpdate(update, new ToolCall("echo", "function", "echo", "{}"));
        excluded = "echo";
        decide("r2", "confirmMemoryUpdate", ConversationTranscript.toolResult(update, "updated"));
        assertEquals(ConversationRunStatus.FAILED, store.status);
        assertTrue(store.decisions.isEmpty());
    }

    @Test
    void modelFailureDoesNotRepeatDelete() {
        model.reply(AssistantMessage.builder().toolCalls(List.of(delete)).build());
        model.replies.add(Flux.error(new IllegalStateException("模型失败")));
        chat("r1", null);
        assertEquals(ConversationRunStatus.FAILED, store.status);
        assertEquals(1, userMemoryService.deleteCount);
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
        assertEquals(0, userMemoryService.updateCount);
        assertEquals(0, userMemoryService.deleteCount);
        model.reply(AssistantMessage.builder().toolCalls(List.of(update)).build());
        model.reply(new AssistantMessage("已更新"));
        chat("r3", null);
        assertEquals(List.of("memory_search", "memory_upsert", "memory_delete"), memoryTools(5));
        assertNull(pending());
        assertEquals(1, userMemoryService.updateCount);
    }

    private List<String> memoryTools(int index) {
        ToolCallingChatOptions options = (ToolCallingChatOptions) model.requests.get(index).getOptions();
        List<ToolCallback> tools = options.getToolCallbacks().stream().filter(MemoryTool.class::isInstance).toList();
        JsonMapper json = JsonMapper.builder().build();
        for (ToolCallback tool : tools) {
            if (tool instanceof MemoryDeleteTool) continue;
            String description = json.readTree(tool.getToolDefinition().inputSchema()).at("/properties/tags/description").asString();
            assertTrue(description.contains("[\"偏好\"]"));
        }
        return tools.stream().map(tool -> tool.getToolDefinition().name()).toList();
    }
}
