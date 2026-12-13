package com.dataagent.runtime.agent;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.chat.AdmittedRun;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.QuestionReply;
import com.dataagent.model.persistence.CheckpointState;
import com.dataagent.model.persistence.ConversationRunStatus;
import com.dataagent.model.persistence.RunStartContext;
import com.dataagent.runtime.helper.ConversationTranscript;
import com.dataagent.runtime.hook.AgentHooks;
import com.dataagent.runtime.toolexecutor.ToolExecutor;
import com.dataagent.runtime.workflow.WorkflowRunner;
import com.dataagent.tool.memory.MemoryTool;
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
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.execution.DefaultToolExecutionExceptionProcessor;
import reactor.core.publisher.Flux;

import static org.junit.jupiter.api.Assertions.*;

class MemoryBatchTest {
    private final AccountIdentity identity = new AccountIdentity(UUID.randomUUID());
    private final ScriptedChatModel model = new ScriptedChatModel();
    private final RecordingConversationStore store = new RecordingConversationStore();
    private final FixedMemoryReader reader = new FixedMemoryReader();
    private final UUID x = UUID.randomUUID();
    private final UUID y = UUID.randomUUID();
    private final ToolCall search = new ToolCall("search", "function", "memory", "{\"action\":\"search\",\"tags\":[\"偏好\"]}");
    private final ToolCall update = update("update", x);
    private final ToolCall delete = new ToolCall("delete", "function", "memory", "{\"action\":\"delete\",\"id\":\"" + x + "\"}");
    private final AgentHooks hooks = new AgentHooks(List.of());
    private final ReactAgent agent = new ReactAgent("assistant", "规则", new ModelStreamCaller(model, List.of()),
            hooks, new ToolExecutor(new DefaultToolExecutionExceptionProcessor(false), hooks, List.of()), this::tools);
    private String excluded;

    private Stream<ToolCallback> tools() {
        MemoryTool memory = new MemoryTool(reader);
        memory.bind(identity.userId(), false);
        return Stream.<ToolCallback>of(memory, new NamedStubToolCallback("echo"))
                .filter(tool -> !tool.getToolDefinition().name().equals(excluded));
    }

    private ToolCall update(String callId, UUID id) {
        return new ToolCall(callId, "function", "memory",
                "{\"action\":\"upsert\",\"id\":\"" + id + "\",\"content\":\"新内容\",\"tags\":[\"偏好\"]}");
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
        assertEquals(1, reader.searchCount);
        assertEquals(List.of("search", "update", "delete"), results().stream().map(ToolResultPart::id).toList());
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
        assertEquals(1, reader.searchCount);
        assertEquals("true", results().get(2).attributes().get(ConversationTranscript.TOOL_SKIPPED));
        model.reply(AssistantMessage.builder().toolCalls(List.of(search, update)).build());
        chat("r4", null);
        assertEquals("update", pending().toolCallId());
        assertEquals(2, reader.searchCount);
    }

    @Test
    void checksScopeBeforeResolving() {
        start(update);
        excluded = "memory";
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
}
