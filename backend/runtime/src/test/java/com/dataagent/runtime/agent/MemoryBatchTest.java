package com.dataagent.runtime.agent;

import com.dataagent.model.account.AccountToolContext;
import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.PendingToolBatch;
import com.dataagent.model.chat.QuestionReply;
import com.dataagent.model.chat.UserAnswer;
import com.dataagent.model.persistence.ConversationRunStatus;
import com.dataagent.model.tool.AgentTool;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.runtime.hook.AgentHooks;
import com.dataagent.runtime.hookImpl.MemoryTagsHook;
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
import com.dataagent.model.agent.AcceptedRun;
import com.dataagent.model.agent.RunContext;

import static org.junit.jupiter.api.Assertions.*;

class MemoryBatchTest {
    private final AccountIdentity identity = new AccountIdentity(UUID.randomUUID());
    private final Map<String, Object> toolContext = Map.of(AccountToolContext.TOOL_CONTEXT_KEY,
            new AccountToolContext(identity.userId(), null, null, 1L, null));
    private final ScriptedChatModel model = new ScriptedChatModel();
    private final RecordingConversationStore store = new RecordingConversationStore();
    private final FixedUserMemoryService userMemoryService = new FixedUserMemoryService();
    private final UUID x = UUID.randomUUID();
    private final ToolCall search = new ToolCall("search", "function", "memory_search", "{\"tags\":[\"偏好\"]}");
    private final ToolCall update = update("update", x);
    private final ToolCall delete = new ToolCall("delete", "function", "memory_delete", "{\"id\":\"" + x + "\"}");
    private final AgentHooks hooks = new AgentHooks(List.of(new MemoryTagsHook(userMemoryService)));
    private final ReactAgent agent = new ReactAgent("assistant", "规则", new ModelStreamCaller(model, List.of()),
            hooks, new ToolExecutor(new DefaultToolExecutionExceptionProcessor(false), hooks, List.of()), this::tools);

    private Stream<AgentTool> tools() {
        return Stream.<AgentTool>of(new MemorySearchTool(userMemoryService), new MemoryUpsertTool(userMemoryService),
                        new MemoryDeleteTool(userMemoryService), new NamedStubToolCallback("echo"), new AskUserTool(),
                        new StartWorkflowTool(Map.of("demo", "演示")));
    }

    private ToolCall update(String callId, UUID id) {
        return new ToolCall(callId, "function", "memory_upsert",
                "{\"id\":\"" + id + "\",\"content\":\"新内容\",\"tags\":[\"偏好\"]}");
    }

    private void chat(String runId, QuestionReply reply) {
        UserAnswer answer = reply == null ? null : new UserAnswer(reply, "确认", "2026-12-13T00:00:00Z");
        AcceptedRun accepted = new AcceptedRun(
                new RunContext(identity, "s", runId, toolContext), store.restoreChat(), null, answer);
        ChatRuntime runtime = new ChatRuntime(Optional.of(agent), new WorkflowRunner(store, List.of()), store);
        runtime.run(accepted, reply == null ? "开始" : "确认", event -> {});
    }

    private PendingQuestion pending() {
        return store.checkpoint.pendingQuestion();
    }

    private List<ToolResultPart> results() {
        return model.requests.get(model.requests.size() - 1).getInstructions().stream().filter(ToolResponseMessage.class::isInstance)
                .map(ToolResponseMessage.class::cast).findFirst().orElseThrow().getResults();
    }

    @Test
    void pendingQuestionAndReplyCarryNoMemoryConfirmationSnapshot() {
        assertEquals(List.of("mode", "pendingQuestion", "completedReceipts", "origin", "fromWorkflowInstanceId"),
                java.util.Arrays.stream(PendingToolBatch.class.getRecordComponents())
                        .map(java.lang.reflect.RecordComponent::getName).toList());
        assertEquals(List.of("toolCallId", "selectedAction"),
                java.util.Arrays.stream(QuestionReply.class.getRecordComponents())
                        .map(java.lang.reflect.RecordComponent::getName).toList());
    }

    @Test
    void askingForConfirmationDoesNotWriteUntilTheModelCallsTheWriteTool() {
        ToolCall ask = new ToolCall("ask", "function", AskUserTool.NAME,
                "{\"question\":\"确认修改记忆？\",\"options\":[\"确认\",\"取消\"]}");
        model.reply(AssistantMessage.builder().toolCalls(List.of(ask)).build());
        chat("r1", null);

        assertEquals("ask", pending().toolCallId());
        assertEquals(0, userMemoryService.updateCount);

        model.reply(AssistantMessage.builder().toolCalls(List.of(update)).build());
        model.reply(new AssistantMessage("已修改"));
        chat("r2", new QuestionReply("ask", null));

        assertEquals(ConversationRunStatus.COMPLETED, store.status);
        assertNull(pending());
        assertEquals(1, userMemoryService.updateCount);
        assertEquals("确认", results().get(0).toToolResponse().responseData());
        assertTrue(store.writes.stream().anyMatch(write -> write.startsWith("update/")));
    }

    @Test
    void writesAreOrdinaryCallsWithoutAPendingQuestion() {
        model.reply(AssistantMessage.builder().toolCalls(List.of(search, update, delete)).build());
        model.reply(new AssistantMessage("完成"));
        chat("r1", null);
        assertEquals(ConversationRunStatus.COMPLETED, store.status);
        assertNull(pending());
        assertEquals(1, userMemoryService.searchCount);
        assertEquals(1, userMemoryService.updateCount);
        assertEquals(1, userMemoryService.deleteCount);
        assertEquals(List.of("memory_search", "memory_upsert", "memory_delete"),
                results().stream().map(ToolResultPart::name).toList());
        assertTrue(results().stream().noneMatch(ToolResultPart::isError));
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
        graph.addAgentNode("plan", planner, "规划 {request}", "plan");
        graph.addAgentNode("develop", developer, "开发 {plan}", "result");
        graph.addEdge(WorkflowGraph.START, "plan");
        graph.addEdge("plan", "develop");
        graph.addEdge("develop", WorkflowGraph.END);
        ChatRuntime runtime = new ChatRuntime(Optional.of(agent), new WorkflowRunner(store, List.of(graph)), store);
        ToolCall handoff = new ToolCall("start", "function", StartWorkflowTool.NAME,
                "{\"workflow\":\"demo\",\"request\":\"开发\"}");
        ToolCall ask = new ToolCall("ask", "function", AskUserTool.NAME, "{\"question\":\"继续吗？\"}");
        model.reply(AssistantMessage.builder().toolCalls(List.of(handoff)).build());
        model.reply(AssistantMessage.builder().toolCalls(List.of(search, ask, update)).build());
        AcceptedRun firstRun = new AcceptedRun(
                new RunContext(identity, "s", "r1", toolContext), null, null, null);
        runtime.run(firstRun, "开发", event -> {});
        assertEquals("ask", store.workflow.pendingQuestion().toolCallId());
        UserAnswer answer = new UserAnswer(new QuestionReply("ask", null), "继续", "2026-12-13T01:00:00Z");
        WorkflowSnapshot claimed = store.workflow.withVersion(store.workflow.instanceVersion() + 1);
        model.reply(new AssistantMessage("计划"));
        model.reply(AssistantMessage.builder().toolCalls(List.of(delete, search)).build());
        model.reply(new AssistantMessage("完成"));
        model.reply(new AssistantMessage("主助手汇总完成"));
        AcceptedRun secondRun = new AcceptedRun(
                new RunContext(identity, "s", "r2", toolContext), store.restoreChat(), claimed, answer);
        runtime.run(secondRun, "继续", event -> {});
        assertEquals("主助手汇总完成", store.answer.getText());
        assertEquals(2, userMemoryService.searchCount);
        for (int index = 1; index <= 4; index++) {
            assertEquals(List.of("memory_search"), memoryTools(index));
        }
        // 工作流结束回到主 Agent 汇总时，主 Agent 拥有完整记忆读写工具。
        assertEquals(List.of("memory_search", "memory_upsert", "memory_delete"), memoryTools(5));
        ToolResponseMessage afterAsk = model.requests.get(2).getInstructions().stream()
                .filter(ToolResponseMessage.class::isInstance).map(ToolResponseMessage.class::cast).findFirst().orElseThrow();
        assertTrue(afterAsk.getResults().stream().anyMatch(receipt -> receipt.isError()
                && "true".equals(receipt.attributes().get("runtime.toolSkipped"))));
        ToolResponseMessage developResp = model.requests.get(4).getInstructions().stream()
                .filter(ToolResponseMessage.class::isInstance).map(ToolResponseMessage.class::cast).findFirst().orElseThrow();
        assertTrue(developResp.getResults().stream().anyMatch(receipt -> receipt.isError()
                && receipt.toToolResponse().responseData().contains("工具未提供或无权调用")));
        assertEquals(0, userMemoryService.updateCount);
        assertEquals(0, userMemoryService.deleteCount);
        model.reply(AssistantMessage.builder().toolCalls(List.of(update)).build());
        model.reply(new AssistantMessage("已更新"));
        chat("r3", null);
        assertEquals(List.of("memory_search", "memory_upsert", "memory_delete"), memoryTools(6));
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
