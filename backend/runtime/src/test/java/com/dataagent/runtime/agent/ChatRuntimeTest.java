package com.dataagent.runtime.agent;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.account.AccountToolContext;
import com.dataagent.model.agent.AcceptedRun;
import com.dataagent.model.agent.AgentEvent;
import com.dataagent.model.agent.AgentEventType;
import com.dataagent.model.agent.AgentLoopState;
import com.dataagent.model.agent.AgentTerminalStatus;
import com.dataagent.model.agent.ReactRunScope;
import com.dataagent.model.agent.RunContext;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.PendingToolBatch;
import com.dataagent.model.knowledge.KnowledgeBaseSummary;
import com.dataagent.model.knowledge.KnowledgeRetriever;
import com.dataagent.model.knowledge.KnowledgeSearchHit;
import com.dataagent.model.persistence.ConversationRunStatus;
import com.dataagent.model.tool.AgentTool;
import com.dataagent.model.tool.BatchStopSignal;
import com.dataagent.model.tool.StopBatchResult;
import com.dataagent.model.tool.ToolBatchOrigin;
import com.dataagent.model.tool.ToolReceiptResult;
import com.dataagent.model.workflow.WorkflowNodeStatus;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.runtime.helper.ConversationTranscript;
import com.dataagent.runtime.hook.AgentHooks;
import com.dataagent.runtime.interceptor.ModelInterceptor;
import com.dataagent.runtime.hookImpl.ConversationSummarizerHook;
import com.dataagent.runtime.hookImpl.KnowledgeContextHook;
import com.dataagent.runtime.interceptorImpl.SkillCatalogInterceptor;
import com.dataagent.runtime.toolexecutor.ToolExecutor;
import com.dataagent.runtime.workflow.WorkflowGraph;
import com.dataagent.runtime.workflow.WorkflowRunner;
import com.dataagent.tool.chat.AskUserTool;
import com.dataagent.tool.knowledge.SearchKnowledgeTool;
import com.dataagent.tool.skills.FileSystemSkillRegistry;
import com.dataagent.tool.workflow.StartWorkflowTool;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.ReasoningPart;
import org.springframework.ai.chat.messages.part.StreamingParts;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.execution.DefaultToolExecutionExceptionProcessor;
import reactor.core.publisher.Flux;

import static org.junit.jupiter.api.Assertions.*;

class ChatRuntimeTest {
    private final AccountIdentity identity = new AccountIdentity(UUID.randomUUID());
    private final ScriptedChatModel model = new ScriptedChatModel();
    private final RecordingConversationStore store = new RecordingConversationStore();
    private final List<AgentEvent> events = new ArrayList<>();
    private final List<AgentTool> tools = List.of(new NamedStubToolCallback("echo"), new AskUserTool(),
            new StartWorkflowTool(Map.of("demo", "演示")));

    private final List<String> knowledgeQueries = new ArrayList<>();
    private final List<UUID> catalogLoads = new ArrayList<>();
    private final RecordingHook recording = new RecordingHook(0, new ArrayList<>());
    private final List<AgentLoopState> states = new ArrayList<>();
    private final List<AgentTool> searchTools = new ArrayList<>();
    private final List<Map<String, Object>> visits = new ArrayList<>();
    private ReactAgent agent;
    private ChatRuntime runtime;

    @BeforeEach
    void setup(@TempDir Path skills) throws IOException {
        KnowledgeRetriever retriever = (userId, query, kb, topK) -> {
            assertEquals(identity.userId(), userId);
            knowledgeQueries.add(query);
            if ("GMV".equals(query)) {
                return List.of(
                        new KnowledgeSearchHit("a", UUID.randomUUID(), "财务", UUID.randomUUID(),
                                "财务指标规范", "交易额", "GMV 扣除退款", 1, List.of()),
                        new KnowledgeSearchHit("b", UUID.randomUUID(), "运营", UUID.randomUUID(),
                                "运营指标规范", "交易额", "GMV 包含退款", 2, List.of()));
            }
            return List.of(new KnowledgeSearchHit("hit", UUID.randomUUID(), "知识库", UUID.randomUUID(),
                    "文件", "章节", "本次命中", 1, List.of()));
        };
        KnowledgeContextHook knowledge = new KnowledgeContextHook(userId -> {
            catalogLoads.add(userId);
            return List.of(new KnowledgeBaseSummary(UUID.randomUUID(), "目录" + catalogLoads.size(), "说明", 2, Instant.EPOCH));
        });
        SkillCatalogInterceptor catalog = new SkillCatalogInterceptor(new FileSystemSkillRegistry(skills));
        AgentHooks hooks = new AgentHooks(List.of(new ConversationSummarizerHook(model, 100_000, 20), knowledge, recording));
        ToolExecutor executor = new ToolExecutor(new DefaultToolExecutionExceptionProcessor(false), hooks, List.of());
        ModelInterceptor capture = (account, state, resolved, attributes, prompt, next) -> {
            states.add(state);
            searchTools.add(resolved.get(SearchKnowledgeTool.NAME));
            visits.add(attributes);
            return next.apply(prompt);
        };
        agent = new ReactAgent("assistant", "规则", new ModelStreamCaller(model, List.of(catalog, capture)),
                hooks, executor, () -> Stream.concat(tools.stream(), Stream.of(new SearchKnowledgeTool(retriever, 5))));
        runtime = new ChatRuntime(Optional.of(agent), new WorkflowRunner(store, List.of()), store);
    }

    @Test void stopsRemainingBatchAfterStopSignal() {
        java.util.concurrent.atomic.AtomicInteger edits = new java.util.concurrent.atomic.AtomicInteger();
        AgentLoopState state = simulateStopBatch(edits, true, false);
        assertEquals(1, edits.get());
        assertNull(state.getPendingToolBatch());
        List<ToolResultPart> receipts = ((ToolResponseMessage) state.messages().get(3)).getResults();
        assertEquals(4, receipts.size());
        assertEquals(List.of("first", "trigger", "second", "ask"), receipts.stream().map(ToolResultPart::id).toList());
        assertEquals("STOP_CODE", state.getStopCode());
        assertEquals(2, events.stream().filter(e -> e.getEventType() == AgentEventType.TOOL_SKIPPED).count());
        assertEquals(1, model.requests.size());
    }

    @Test void stopsResumedBatchAfterStopSignal() {
        java.util.concurrent.atomic.AtomicInteger edits = new java.util.concurrent.atomic.AtomicInteger();
        AgentLoopState state = simulateStopBatch(edits, true, true);
        assertEquals(1, edits.get());
        assertNull(state.getPendingToolBatch());
        assertEquals("STOP_CODE", state.getStopCode());
        assertEquals(2, model.requests.size());
    }

    @Test void ordinaryErrorDoesNotEndNode() {
        java.util.concurrent.atomic.AtomicInteger edits = new java.util.concurrent.atomic.AtomicInteger();
        AgentLoopState state = simulateStopBatch(edits, false, false);
        assertEquals(2, edits.get());
        assertNotNull(state.getPendingToolBatch());
        assertNull(state.getStopCode());
    }

    private AgentLoopState simulateStopBatch(java.util.concurrent.atomic.AtomicInteger edits, boolean emitStop, boolean resume) {
        AgentHooks hooks = new AgentHooks(List.of());
        ToolExecutor executor = new ToolExecutor(new DefaultToolExecutionExceptionProcessor(false), hooks,
                List.of((state, call, toolContext, next) -> {
                    if ("git_edit".equals(call.name())) edits.incrementAndGet();
                    if ("probe".equals(call.name())) {
                        ToolResultPart receipt = new ToolResultPart(call.id(), call.name(),
                                List.of(TextPart.of("probe error")), true, null, Map.of());
                        if (emitStop) {
                            return new StopBatchResult(receipt, new BatchStopSignal("STOP_CODE", "依赖不可用，后续已跳过", true));
                        }
                        return new ToolReceiptResult(receipt);
                    }
                    return next.apply(call);
                }));
        ReactAgent node = new ReactAgent("developer", "开发", new ModelStreamCaller(model, List.of()), hooks, executor,
                () -> Stream.of(new NamedStubToolCallback("git_edit"), new NamedStubToolCallback("probe"),
                        new AskUserTool()));
        RunExecution execution = new RunExecution(new RunContext(identity, "s", "r1", Map.of()), events::add, store);
        ReactRunScope nodeScope = ReactRunScope.workflowNode(WorkflowSnapshot.start("demo", 1, "draft", Map.of()));
        AgentLoopState state = new AgentLoopState(List.of(new org.springframework.ai.chat.messages.SystemMessage("开发"),
                new org.springframework.ai.chat.messages.UserMessage("生成模型")));
        List<ToolCall> calls = new ArrayList<>();
        calls.add(new ToolCall("first", "function", "git_edit", "{}"));
        if (resume) calls.add(new ToolCall("q", "function", "ask_user", "{\"question\":\"确认？\"}"));
        calls.add(new ToolCall("trigger", "function", "probe", "{}"));
        calls.add(new ToolCall("second", "function", "git_edit", "{}"));
        calls.add(ask());
        model.reply(batch(calls.toArray(ToolCall[]::new)));
        if (resume) {
            model.reply(batch(new ToolCall("trigger2", "function", "probe", "{}"),
                    new ToolCall("second2", "function", "git_edit", "{}")));
        }
        node.run(execution, state, null, nodeScope);
        if (resume) node.run(execution, state, "确认", nodeScope);
        return state;
    }

    @Test void stopSignalOnRootToolSkipsTrailingAndStillGeneratesFinalSummary() {
        AgentHooks hooks = new AgentHooks(List.of());
        ToolExecutor executor = new ToolExecutor(new DefaultToolExecutionExceptionProcessor(false), hooks,
                List.of((state, call, toolContext, next) -> {
                    if ("probe".equals(call.name())) {
                        ToolResultPart receipt = new ToolResultPart(call.id(), call.name(),
                                List.of(TextPart.of("SOURCE_MISSING")), true, null, Map.of());
                        return new StopBatchResult(receipt, new BatchStopSignal("SOURCE_MISSING", "来源不可用，本批后续已跳过", true));
                    }
                    return next.apply(call);
                }));
        ReactAgent root = new ReactAgent("assistant", "规则", new ModelStreamCaller(model, List.of()), hooks, executor,
                () -> Stream.of(new NamedStubToolCallback("probe"), new NamedStubToolCallback("echo")));
        runtime = new ChatRuntime(Optional.of(root), new WorkflowRunner(store, List.of()), store);
        model.reply(batch(new ToolCall("p1", "function", "probe", "{}"), echo("skipped")));
        model.reply(new AssistantMessage("已停止后续操作，请先配置来源。"));

        chat("查询");

        assertEquals(ConversationRunStatus.COMPLETED, store.status);
        assertEquals("已停止后续操作，请先配置来源。", store.answer.getText());
        assertEquals(2, model.requests.size());
        assertEquals(1, events.stream().filter(e -> e.getEventType() == AgentEventType.TOOL_SKIPPED).count());
        ToolCallingChatOptions finalOptions = (ToolCallingChatOptions) model.requests.get(1).getOptions();
        assertTrue(finalOptions.getToolCallbacks().isEmpty());
    }

    @Test void stopSignalSkipsParentBatchAndDisablesRootTools() {
        parentAfterStopSignal(false);
    }

    @Test void resumedWorkflowStopSignalSkipsParentBatch() {
        parentAfterStopSignal(true);
    }

    private void parentAfterStopSignal(boolean pause) {
        java.util.concurrent.atomic.AtomicInteger writes = new java.util.concurrent.atomic.AtomicInteger();
        AgentHooks hooks = new AgentHooks(List.of());
        ToolExecutor executor = new ToolExecutor(new DefaultToolExecutionExceptionProcessor(false), hooks,
                List.of((state, call, toolContext, next) -> {
                    if (call.name().startsWith("git_")) writes.incrementAndGet();
                    if ("probe".equals(call.name()) && "demo".equals(toolContext.getContext().get(AgentTool.WORKFLOW_NAME))) {
                        ToolResultPart receipt = new ToolResultPart(call.id(), call.name(),
                                List.of(TextPart.of("SOURCE_MISSING")), true, null, Map.of());
                        return new StopBatchResult(receipt, new BatchStopSignal("SOURCE_MISSING", "来源不可用，本批后续操作已跳过", true));
                    }
                    return next.apply(call);
                }));
        ReactAgent root = new ReactAgent("assistant", "规则", new ModelStreamCaller(model, List.of()), hooks, executor,
                () -> Stream.of(new StartWorkflowTool(Map.of("demo", "演示")), new AskUserTool(),
                        new NamedStubToolCallback("git_edit"), new NamedStubToolCallback("git_commit"),
                        new NamedStubToolCallback("probe")));
        WorkflowGraph graph = new WorkflowGraph("demo", 1);
        graph.addAgentNode("draft", root.forNode("developer"), "核实来源", "draft");
        graph.addConditionEdge("draft", context -> {
            if (context.isStopped()) {
                context.variables().put("result", "停止原因：" + context.stopCode());
            }
            return WorkflowGraph.END;
        });
        graph.addEdge(WorkflowGraph.START, "draft");
        runtime = new ChatRuntime(Optional.of(root), new WorkflowRunner(store, List.of(graph)), store);
        model.reply(batch(new ToolCall("start", "function", StartWorkflowTool.NAME,
                        "{\"workflow\":\"demo\",\"request\":\"核实订单\"}"),
                new ToolCall("modify", "function", "git_edit", "{}"),
                new ToolCall("commit", "function", "git_commit", "{}"), ask()));
        if (pause) model.reply(batch(ask()));
        model.reply(batch(new ToolCall("source", "function", "probe", "{}")));
        model.reply(new AssistantMessage("请先处理依赖后继续"));
        chat("开始");
        assertNull(store.workflow);
        confirmWorkflow("r2");
        if (pause) {
            resumeInRun("r3", "继续", store.workflow.withVersion(store.workflow.instanceVersion() + 1));
        }
        assertEquals("COMPLETED", store.workflowStatus);
        assertEquals(0, writes.get());
        assertNull(store.checkpoint.getPendingToolBatch());
        assertNull(store.checkpoint.getActiveWorkflow());
        assertEquals(3, events.stream().filter(e -> e.getEventType() == AgentEventType.TOOL_SKIPPED).count());
        ToolCallingChatOptions options = (ToolCallingChatOptions) model.requests.get(model.requests.size() - 1).getOptions();
        assertTrue(options.getToolCallbacks().isEmpty());
        assertNotNull(store.checkpoint);
    }

    private void chat(String input) {
        AcceptedRun accepted = new AcceptedRun(new RunContext(identity, "s", "r1", Map.of()), null);
        runtime.run(accepted, input, events::add);
    }

    private void confirmWorkflow(String runId) {
        AcceptedRun accepted = new AcceptedRun(new RunContext(identity, "s", runId, Map.of()), store.restoreChat());
        runtime.run(accepted, StartWorkflowTool.CONFIRM_REPLY, events::add);
    }

    private void resume(String input, WorkflowSnapshot workflow) {
        resumeInRun("r2", input, workflow);
    }

    private void resumeInRun(String runId, String input, WorkflowSnapshot workflow) {
        AgentLoopState restored = store.restoreChat();
        if (workflow != null) {
            restored.setActiveWorkflow(workflow);
        }
        AcceptedRun accepted = new AcceptedRun(new RunContext(identity, "s", runId, Map.of()), restored);
        runtime.run(accepted, input, events::add);
    }

    @Test
    void workflowStartedAfterAskUserReceivesConfirmedRequestDirectly() {
        WorkflowGraph graph = new WorkflowGraph("demo", 1);
        graph.addActionNode("done", context -> context.variables().put("result", "ok"));
        graph.addEdge(WorkflowGraph.START, "done");
        graph.addEdge("done", WorkflowGraph.END);
        runtime = new ChatRuntime(Optional.of(agent), new WorkflowRunner(store, List.of(graph)), store);

        model.reply(batch(ask()));
        chat("构建订单宽表模型");
        model.reply(batch(start()));
        resume("确认用 ods_order", null);
        assertNull(store.workflow);
        assertEquals(StartWorkflowTool.QUESTION_KIND, store.checkpoint.pendingQuestion().questionKind());

        model.reply(new AssistantMessage("完成"));
        confirmWorkflow("r3");

        assertEquals("确认需求", store.workflow.variables().get("request"));
    }

    @Test
    void humanQuestionResumesWorkflowAndReturnsResultToMainAgentForSummary() {
        WorkflowGraph graph = new WorkflowGraph("demo", 1);
        graph.addHumanNode("review", context -> new PendingQuestion("review", "继续吗？", List.of()),
                (context, answer) -> context.variables().put("result", "工作流结果：" + answer));
        graph.addEdge(WorkflowGraph.START, "review");
        graph.addEdge("review", WorkflowGraph.END);
        runtime = new ChatRuntime(Optional.of(agent), new WorkflowRunner(store, List.of(graph)), store);
        model.reply(batch(start()));
        chat("开始");
        assertFalse(store.checkpoint.inWorkflow());
        assertEquals("start", store.checkpoint.pendingQuestion().toolCallId());

        confirmWorkflow("r2");

        assertTrue(store.checkpoint.inWorkflow());
        assertNull(store.checkpoint.getPendingToolBatch().pendingQuestion());
        assertEquals(store.workflow.instanceId(), store.checkpoint.activeWorkflowInstanceId());
        assertEquals("review", store.checkpoint.pendingQuestion().toolCallId());
        assertEquals("继续吗？", store.answer.getText());
        AgentEvent pausedCompleted = events.get(events.size() - 1);
        assertEquals(store.workflow.pendingQuestion(), pausedCompleted.getPendingQuestion());
        assertEquals(AgentEventType.COMPLETED, pausedCompleted.getEventType());
        assertEquals("start", pausedCompleted.getPendingToolCallId());

        model.reply(new AssistantMessage("主助手已汇总：继续"));
        resumeInRun("r3", "继续", store.workflow.withVersion(2));

        assertEquals("COMPLETED", store.workflowStatus);
        assertFalse(store.checkpoint.inWorkflow());
        assertNull(store.checkpoint.getActiveWorkflow());
        assertEquals("主助手已汇总：继续", store.answer.getText());
        assertEquals(2, model.requests.size());
        ToolResponseMessage toolResponse = (ToolResponseMessage) model.requests.get(1).getInstructions().get(3);
        assertEquals("start", toolResponse.getResults().get(0).id());
        assertEquals("工作流结果：继续", toolResponse.getResults().get(0).toToolResponse().responseData());
    }

    @Test
    void humanNodeFollowedByAgentNodePassesAnswerViaVariables() {
        WorkflowGraph graph = new WorkflowGraph("demo", 1);
        ReactAgent reviewer = agent.forNode("reviewer", AskUserTool.NAME);
        graph.addHumanNode("review", context -> new PendingQuestion("review", "继续吗？", List.of()),
                (context, reply) -> context.variables().put("decision", reply));
        graph.addAgentNode("verify", reviewer, "核对草稿：{decision}", "note",
                context -> context.variables().put("result", context.variables().get("decision") + "" + context.variables().get("note")));
        graph.addEdge(WorkflowGraph.START, "review");
        graph.addEdge("review", "verify");
        graph.addEdge("verify", WorkflowGraph.END);
        runtime = new ChatRuntime(Optional.of(agent), new WorkflowRunner(store, List.of(graph)), store);
        model.reply(batch(start()));
        chat("开始");
        confirmWorkflow("r2");

        model.reply(new AssistantMessage("核对完成"));
        model.reply(new AssistantMessage("汇总：继续核对完成"));
        resumeInRun("r3", "继续", store.workflow.withVersion(2));

        assertNull(store.workflow.pendingQuestion());
        assertEquals("汇总：继续核对完成", store.answer.getText());
    }

    @Test
    void failedFinishDuringWorkflowPauseMarksWorkflowFailedWithoutOrphanWaiting() {
        WorkflowGraph graph = new WorkflowGraph("demo", 1);
        graph.addHumanNode("review", context -> new PendingQuestion("review", "继续吗？", List.of()),
                (context, answer) -> context.variables().put("result", answer));
        graph.addEdge(WorkflowGraph.START, "review");
        graph.addEdge("review", WorkflowGraph.END);
        runtime = new ChatRuntime(Optional.of(agent), new WorkflowRunner(store, List.of(graph)), store);
        model.reply(batch(start()));
        chat("开始");
        events.clear();
        store.failOnFinish = true;

        confirmWorkflow("r2");

        assertEquals(ConversationRunStatus.FAILED, store.status);
        assertEquals("FAILED", store.workflowStatus);
        assertEquals(List.of(WorkflowNodeStatus.RUNNING, WorkflowNodeStatus.FAILED), nodeStatuses());
    }

    @Test
    void restoredEmptyChatDoesNotReinsertSystemPrompt() {
        model.reply(new AssistantMessage("完成"));
        store.checkpoint = new AgentLoopState(List.of());
        resume("继续", null);
        assertEquals(List.of("继续", "完成"), store.checkpoint.messages().stream().map(Message::getText).toList());
    }

    @Test
    void resumesAfterTheQuestionAndLinksReceiptsToTheOriginalBatch() {
        model.reply(batch(echo("first"), ask(), echo("last")));
        chat("开始");
        assertEquals("继续吗？", store.answer.getText());
        assertEquals(List.of("assistant/1/1", "first/2/1/r1/1", "finish/3/1"), store.writes);
        assertEquals("ask", store.checkpoint.pendingQuestion().toolCallId());
        model.reply(new AssistantMessage("完成"));
        resume("继续", null);

        assertEquals(List.of("assistant/1/1", "first/2/1/r1/1", "finish/3/1",
                "ask/1/0/r1/1", "last/2/0/r1/1", "finish/3/1"), store.writes);
        ToolResponseMessage results = (ToolResponseMessage) model.requests.get(1).getInstructions().get(3);
        assertEquals(List.of("first", "ask", "last"), results.getResults().stream().map(ToolResultPart::id).toList());
        assertEquals("继续", results.getResults().get(1).toToolResponse().responseData());
        assertNull(store.checkpoint.pendingQuestion());
        assertNotSame(searchTools.get(0), searchTools.get(1));
        assertNotSame(visits.get(0), visits.get(1));
        assertTrue(knowledgeQueries.isEmpty());
        assertEquals("规则", model.requests.get(0).getInstructions().get(0).getText());
        assertEquals("规则", model.requests.get(1).getInstructions().get(0).getText());
        assertEquals("规则", store.checkpoint.messages().get(0).getText());
        assertNotNull(store.checkpoint);
    }

    @Test
    void loadsCatalogOnceWithoutSearchingAcrossModelCalls() {
        model.reply(batch(echo("a"), echo("b")));
        model.reply(new AssistantMessage("答复"));
        chat("  查询  ");

        assertTrue(knowledgeQueries.isEmpty());
        assertEquals(List.of(identity.userId()), catalogLoads);
        assertSame(searchTools.get(0), searchTools.get(1));
        assertEquals(List.of("assistant/1/1", "a/2/1/r1/1", "b/3/1/r1/1", "finish/4/2"), store.writes);
        assertEquals(List.of("规则", "规则"), model.requests.stream()
                .map(prompt -> prompt.getInstructions().get(0).getText()).toList());
        assertEquals(List.of(AgentEventType.STARTED, AgentEventType.MODEL_STARTED, AgentEventType.MODEL_COMPLETED,
                AgentEventType.TOOL_STARTED, AgentEventType.TOOL_COMPLETED, AgentEventType.TOOL_STARTED,
                AgentEventType.TOOL_COMPLETED, AgentEventType.MODEL_STARTED, AgentEventType.TEXT_DELTA,
                AgentEventType.MODEL_COMPLETED, AgentEventType.COMPLETED),
                events.stream().map(AgentEvent::getEventType).toList());
    }

    @Test
    void pausesUntilTheMetricIsChosen() {
        AccountToolContext account = new AccountToolContext(identity.userId(), "repo", "token", 1L, null);
        AcceptedRun accepted = new AcceptedRun(new RunContext(identity, "s", "r1", Map.of(AccountToolContext.TOOL_CONTEXT_KEY, account)),
                null);
        model.reply(batch(new ToolCall("search", "function", SearchKnowledgeTool.NAME, "{\"query\":\"GMV\"}")));
        model.reply(batch(new ToolCall("gmv-1", "function", "ask_user",
                "{\"question\":\"财务《财务指标规范》交易额扣除退款，运营《运营指标规范》交易额包含退款，采用哪种？\"}")));
        runtime.run(accepted, "支付 100 元退款 20 元的 GMV 是多少？", events::add);

        ToolResponseMessage results = (ToolResponseMessage) model.requests.get(1).getInstructions().get(3);
        String hits = results.getResults().get(0).toToolResponse().responseData();
        assertTrue(hits.contains("GMV 扣除退款"));
        assertTrue(hits.contains("GMV 包含退款"));
        assertEquals("gmv-1", store.checkpoint.pendingQuestion().toolCallId());
        assertEquals(2, model.requests.size());

        model.reply(batch(new ToolCall("gmv-2", "function", "ask_user",
                "{\"question\":\"本次 GMV 要扣除退款还是包含退款？\"}")));
        resume("再想想", null);
        assertEquals("gmv-2", store.checkpoint.pendingQuestion().toolCallId());
        assertEquals(3, model.requests.size());
        assertEquals(List.of("GMV"), knowledgeQueries);

        model.reply(new AssistantMessage("80 元"));
        resume("扣除退款", null);
        assertNull(store.checkpoint.pendingQuestion());
        assertEquals("80 元", store.answer.getText());
    }

    @Test
    void onlySearchesForTheQueryRequestedByTheKnowledgeTool() {
        AccountToolContext account = new AccountToolContext(identity.userId(), "repo", "token", 1L, null);
        AcceptedRun accepted = new AcceptedRun(new RunContext(identity, "s", "r1", Map.of(AccountToolContext.TOOL_CONTEXT_KEY, account)),
                null);
        model.reply(batch(new ToolCall("search", "function", SearchKnowledgeTool.NAME, "{\"query\":\"退款口径\"}")));
        model.reply(new AssistantMessage("答复"));

        runtime.run(accepted, "怎么计算退款？", events::add);

        assertEquals(List.of("退款口径"), knowledgeQueries);
        ToolResponseMessage results = (ToolResponseMessage) model.requests.get(1).getInstructions().get(3);
        assertTrue(results.getResults().get(0).toToolResponse().responseData().contains("本次命中"));
        assertEquals("规则", model.requests.get(1).getInstructions().get(0).getText());
    }


    @Test
    void streamsReasoningDeltasFromTextSummaryAndLegacyThought() {
        AssistantMessage partialText = AssistantMessage.builder()
                .parts(List.of(StreamingParts.partial(ReasoningPart.of("第一步"), 0))).build();
        AssistantMessage partialSummary = AssistantMessage.builder()
                .parts(List.of(StreamingParts.partial(new ReasoningPart(null, "摘要", null, Map.of()), 0))).build();
        AssistantMessage completeReasoning = AssistantMessage.builder()
                .parts(List.of(StreamingParts.complete(ReasoningPart.of("第一步摘要"), 0))).build();
        AssistantMessage legacyThought = AssistantMessage.builder()
                .content("旧思考").properties(Map.of("isThought", true)).build();
        model.replies.add(Flux.just(
                new ChatResponse(List.of(new Generation(partialText))),
                new ChatResponse(List.of(new Generation(partialSummary))),
                new ChatResponse(List.of(new Generation(completeReasoning))),
                new ChatResponse(List.of(new Generation(legacyThought))),
                new ChatResponse(List.of(new Generation(new AssistantMessage("最终回答"))))));

        chat("开始");

        assertEquals(ConversationRunStatus.COMPLETED, store.status);
        assertEquals(List.of("第一步", "摘要", "旧思考"), events.stream()
                .filter(e -> e.getEventType() == AgentEventType.REASONING_DELTA)
                .map(AgentEvent::getText).toList());
        assertEquals(List.of("最终回答"), events.stream()
                .filter(e -> e.getEventType() == AgentEventType.TEXT_DELTA)
                .map(AgentEvent::getText).toList());
        assertEquals("最终回答", store.answer.getText());
    }

    @Test
    void streamFailurePersistsPartialReasoningAndVisibleText() {
        AssistantMessage thought = AssistantMessage.builder().content("思考").properties(Map.of("isThought", true)).build();
        model.replies.add(Flux.concat(
                Flux.just(new ChatResponse(List.of(new Generation(thought))),
                        new ChatResponse(List.of(new Generation(new AssistantMessage("部分答案"))))),
                Flux.error(new IllegalStateException("上游中断"))));
        chat("开始");
        assertEquals(ConversationRunStatus.FAILED, store.status);
        assertEquals("部分答案", store.answer.getText());
        assertEquals(List.of("思考"), store.answer.getParts().stream()
                .filter(ReasoningPart.class::isInstance).map(ReasoningPart.class::cast)
                .map(ReasoningPart::text).toList());
        assertEquals(List.of("思考"), events.stream().filter(e -> e.getEventType() == AgentEventType.REASONING_DELTA)
                .map(AgentEvent::getText).toList());
        assertEquals(List.of("部分答案"), events.stream().filter(e -> e.getEventType() == AgentEventType.TEXT_DELTA)
                .map(AgentEvent::getText).toList());
    }

    @Test
    void streamFailureWithOnlyReasoningPersistsPartialReasoning() {
        AssistantMessage thought = AssistantMessage.builder().parts(List.of(ReasoningPart.of("仅思考"))).build();
        model.replies.add(Flux.concat(
                Flux.just(new ChatResponse(List.of(new Generation(thought)))),
                Flux.error(new IllegalStateException("上游中断"))));
        chat("开始");
        assertEquals(ConversationRunStatus.FAILED, store.status);
        assertNotNull(store.answer);
        assertEquals("", store.answer.getText());
        assertEquals(List.of("仅思考"), store.answer.getParts().stream()
                .filter(ReasoningPart.class::isInstance).map(ReasoningPart.class::cast)
                .map(ReasoningPart::text).toList());
    }

    @Test
    void suppressesReasoningInsideWorkflowNodes() {
        plannerGraph(agent.forNode("planner"));
        model.reply(batch(start()));
        chat("开始");
        events.clear();

        model.reply(AssistantMessage.builder()
                .parts(List.of(ReasoningPart.of("子节点内部思考"), TextPart.of("子节点结论"))).build());
        model.reply(AssistantMessage.builder()
                .parts(List.of(ReasoningPart.of("主代理总结思考"), TextPart.of("主代理结论"))).build());
        confirmWorkflow("r2");

        assertEquals(ConversationRunStatus.COMPLETED, store.status);
        assertEquals(List.of("主代理总结思考"), events.stream()
                .filter(e -> e.getEventType() == AgentEventType.REASONING_DELTA)
                .map(AgentEvent::getText).toList());
    }

    @Test
    void stopsAtTheModelIterationLimit() {
        for (int index = 0; index < 100; index++) model.reply(batch(echo("c" + index)));
        chat("开始");

        assertEquals(100, model.requests.size());
        assertEquals(ConversationRunStatus.ITERATION_LIMIT, store.status);
        assertEquals(AgentTerminalStatus.ITERATION_LIMIT, events.get(events.size() - 1).getTerminalStatus());
    }

    @Test
    void subAgentAssistantMessagePersistsOnlyToolCallsWithoutReasoningOrText() {
        plannerGraph(agent.forNode("planner"));
        model.reply(batch(start()));
        chat("开始");
        events.clear();

        model.reply(AssistantMessage.builder()
                .parts(List.of(ReasoningPart.of("子节点内部思考"), TextPart.of("子节点引导语")))
                .toolCalls(List.of(echo("sub-tool"))).build());
        model.reply(new AssistantMessage("子节点结论"));
        model.reply(new AssistantMessage("主代理结论"));
        confirmWorkflow("r2");

        assertEquals(ConversationRunStatus.COMPLETED, store.status);
        assertEquals(2, store.persistedAssistants.size());
        AssistantMessage subPersisted = store.persistedAssistants.get(1);
        assertEquals(1, subPersisted.getToolCalls().size());
        assertEquals("sub-tool", subPersisted.getToolCalls().get(0).id());
        assertEquals("", subPersisted.getText());
        assertTrue(subPersisted.getParts().stream().noneMatch(ReasoningPart.class::isInstance));
        assertTrue(events.stream().noneMatch(e -> e.getEventType() == AgentEventType.REASONING_DELTA));
    }

    @Test
    void toolContextReceivesRunModelCallCountStartingFromZeroPerRun() {
        List<Integer> observedIterations = new ArrayList<>();
        AgentHooks hooks = new AgentHooks(List.of());
        ToolExecutor executor = new ToolExecutor(new DefaultToolExecutionExceptionProcessor(false), hooks,
                List.of((state, call, toolContext, next) -> {
                    if ("echo".equals(call.name())) {
                        observedIterations.add((Integer) toolContext.getContext().get(AgentTool.MODEL_ITERATION));
                    }
                    return next.apply(call);
                }));
        ReactAgent root = new ReactAgent("assistant", "规则", new ModelStreamCaller(model, List.of()), hooks, executor,
                () -> Stream.of(new NamedStubToolCallback("echo"), new StartWorkflowTool(Map.of("demo", "演示"))));
        WorkflowGraph graph = new WorkflowGraph("demo", 1);
        graph.addAgentNode("plan", root.forNode("planner"), "规划 {request}", "result");
        graph.addEdge(WorkflowGraph.START, "plan");
        graph.addEdge("plan", WorkflowGraph.END);
        runtime = new ChatRuntime(Optional.of(root), new WorkflowRunner(store, List.of(graph)), store);

        model.reply(batch(start()));
        chat("开始");
        events.clear();

        model.reply(batch(echo("sub")));
        model.reply(new AssistantMessage("规划完成"));
        model.reply(new AssistantMessage("总结完成"));
        confirmWorkflow("r2");

        assertEquals(List.of(1), observedIterations);
        AgentEvent startCompleted = events.stream()
                .filter(e -> e.getEventType() == AgentEventType.TOOL_COMPLETED && "start".equals(e.getToolCall().getToolCallId()))
                .findFirst().orElseThrow();
        assertEquals(0, startCompleted.getModelIteration());
    }

    @Test
    void unlistedToolReturnsErrorReceiptWithoutExecutingAndBatchContinues() {
        model.reply(batch(echo("first"), new ToolCall("other", "function", "absent", "{}")));
        model.reply(new AssistantMessage("已忽略不存在的工具"));
        chat("开始");

        assertEquals(ConversationRunStatus.COMPLETED, store.status);
        ToolResponseMessage receipts = (ToolResponseMessage) model.requests.get(1).getInstructions().get(3);
        assertFalse(receipts.getResults().get(0).isError());
        assertTrue(receipts.getResults().get(1).isError());
        assertTrue(receipts.getResults().get(1).toToolResponse().responseData().contains("absent"));
    }

    @Test
    void publishesToolAndRunCompletionOnlyAfterTheirWrites() {
        model.reply(batch(echo("first"), echo("last")));
        model.reply(new AssistantMessage("答复"));
        AcceptedRun accepted = new AcceptedRun(new RunContext(identity, "s", "r1", Map.of()), null);

        runtime.run(accepted, "开始", event -> {
            if (event.getEventType() == AgentEventType.TOOL_COMPLETED) {
                String id = event.getToolCall().getToolCallId();
                assertTrue(store.writes.stream().anyMatch(write -> write.startsWith(id + "/")));
            }
            if (event.getEventType() == AgentEventType.COMPLETED) {
                assertEquals(ConversationRunStatus.COMPLETED, store.status);
                assertEquals("答复", store.answer.getText());
            }
            events.add(event);
        });

        assertTrue(store.writes.contains("finish/4/2"));
        assertEquals(2, events.stream().filter(event -> event.getEventType() == AgentEventType.TOOL_COMPLETED).count());
        assertEquals(AgentEventType.COMPLETED, events.get(events.size() - 1).getEventType());
    }

    @Test
    void failedReceiptDoesNotPublishCompletionOrExecuteTheNextTool() {
        model.reply(batch(echo("first"), echo("last")));
        store.failOnReceipt = true;
        chat("开始");
        assertEquals(ConversationRunStatus.FAILED, store.status);
        assertEquals(List.of(AgentEventType.STARTED, AgentEventType.MODEL_STARTED, AgentEventType.MODEL_COMPLETED,
                AgentEventType.TOOL_STARTED, AgentEventType.ERROR), events.stream().map(AgentEvent::getEventType).toList());
    }

    private static ToolCall start() {
        return new ToolCall("start", "function", StartWorkflowTool.NAME,
                "{\"workflow\":\"demo\",\"request\":\"确认需求\"}");
    }

    @Test
    void oneShotWorkflowCompletesAfterConfirmationAndMainAgentSummarizesSkippingTrailingTools() {
        WorkflowGraph graph = new WorkflowGraph("demo", 1);
        graph.addActionNode("done", context -> context.variables().put("result", "建模完成"));
        graph.addEdge(WorkflowGraph.START, "done");
        graph.addEdge("done", WorkflowGraph.END);
        runtime = new ChatRuntime(Optional.of(agent), new WorkflowRunner(store, List.of(graph)), store);
        model.reply(batch(start(), echo("tail")));
        chat("开始");
        assertNull(store.workflow);
        assertEquals("start", store.checkpoint.pendingQuestion().toolCallId());

        model.reply(new AssistantMessage("主助手总结：建模已完成"));
        confirmWorkflow("r2");

        assertEquals(2, model.requests.size());
        assertEquals("COMPLETED", store.workflowStatus);
        assertEquals("主助手总结：建模已完成", store.answer.getText());
        assertEquals(1, events.stream().filter(e -> e.getEventType() == AgentEventType.TOOL_SKIPPED).count());
        assertTrue(store.writes.stream().anyMatch(w -> w.startsWith("wf-complete/")));
        assertTrue(store.writes.stream().anyMatch(w -> w.startsWith("start/") && w.endsWith("/r1/1")));
        assertTrue(store.writes.stream().anyMatch(w -> w.startsWith("tail/") && w.endsWith("/r1/1")));
    }

    @Test
    void multiPauseWorkflowPreservesOriginAndSummarizesAtEnd() {
        WorkflowGraph graph = new WorkflowGraph("demo", 1);
        graph.addHumanNode("review", context -> {
            int round = (int) context.variables().getOrDefault("round", 1);
            return new PendingQuestion("review-" + round, "第" + round + "次审阅", List.of(),
                    "review", List.of("revise", "commit"));
        }, (context, answer) -> {
            int round = (int) context.variables().getOrDefault("round", 1);
            String action = "改一下".equals(answer) ? "revise" : "commit";
            context.variables().put("action", action);
            if ("revise".equals(action)) {
                context.variables().put("round", round + 1);
            } else {
                context.variables().put("result", "第" + round + "次审阅后已提交");
            }
        });
        graph.addEdge(WorkflowGraph.START, "review");
        graph.addConditionEdge("review", ctx -> "revise".equals(ctx.variables().get("action")) ? "review" : WorkflowGraph.END);
        runtime = new ChatRuntime(Optional.of(agent), new WorkflowRunner(store, List.of(graph)), store);
        model.reply(batch(start()));
        chat("修改模型");
        confirmWorkflow("r2");
        assertEquals("review-1", store.checkpoint.pendingQuestion().toolCallId());
        assertEquals("review-1", events.get(events.size() - 1).getPendingQuestion().toolCallId());
        assertEquals("r1", store.checkpoint.getPendingToolBatch().origin().runId());

        AcceptedRun thirdRun = new AcceptedRun(new RunContext(identity, "s", "r3", Map.of()),
                store.claimWaitingChat());
        runtime.run(thirdRun, "改一下", events::add);
        assertEquals("review-2", store.checkpoint.pendingQuestion().toolCallId());
        assertEquals("review-2", events.get(events.size() - 1).getPendingQuestion().toolCallId());
        assertEquals("r1", store.checkpoint.getPendingToolBatch().origin().runId());
        assertEquals(1, store.checkpoint.getPendingToolBatch().origin().assistantMessageSequence());

        model.reply(new AssistantMessage("已按你的修改完成提交"));
        AcceptedRun fourthRun = new AcceptedRun(new RunContext(identity, "s", "r4", Map.of()),
                store.claimWaitingChat());
        runtime.run(fourthRun, "提交", events::add);

        assertEquals("COMPLETED", store.workflowStatus);
        assertNull(store.checkpoint.getActiveWorkflow());
        assertEquals("已按你的修改完成提交", store.answer.getText());
        assertTrue(store.writes.stream().anyMatch(w -> w.startsWith("start/") && w.endsWith("/r1/1")));
    }

    @Test
    void mainAgentFailureAfterWorkflowCompletionDoesNotRevertWorkflowStatus() {
        WorkflowGraph graph = new WorkflowGraph("demo", 1);
        graph.addActionNode("done", context -> context.variables().put("result", "已提交"));
        graph.addEdge(WorkflowGraph.START, "done");
        graph.addEdge("done", WorkflowGraph.END);
        runtime = new ChatRuntime(Optional.of(agent), new WorkflowRunner(store, List.of(graph)), store);
        model.reply(batch(start()));
        chat("提交模型");

        model.replies.add(Flux.error(new IllegalStateException("主助手汇总失败")));
        confirmWorkflow("r2");

        assertEquals("COMPLETED", store.workflowStatus);
        assertEquals(ConversationRunStatus.FAILED, store.status);
    }

    private void plannerGraph(ReactAgent planner) {
        WorkflowGraph graph = new WorkflowGraph("demo", 1);
        graph.addAgentNode("plan", planner, "规划 {request}", "result");
        graph.addEdge(WorkflowGraph.START, "plan");
        graph.addEdge("plan", WorkflowGraph.END);
        runtime = new ChatRuntime(Optional.of(agent), new WorkflowRunner(store, List.of(graph)), store);
    }

    private void pausePlanner() {
        plannerGraph(agent.forNode("planner"));
        model.reply(batch(echo("first"), start(), echo("last")));
        chat("需求");
        events.clear();
        model.reply(AssistantMessage.builder().content("内部计划").toolCalls(List.of(ask(), echo("tail"))).build());
        confirmWorkflow("r2");
    }

    private void resumePlanner(WorkflowSnapshot snapshot) {
        WorkflowSnapshot claimed = snapshot.withVersion(snapshot.instanceVersion() + 1);
        resumeInRun("r3", "继续", claimed);
    }

    @Test
    void nodeProgressSurvivesPauseAndScopesOnlyTheChildTools() {
        pausePlanner();
        String visit = store.workflow.nodeVisitId();
        model.reply(new AssistantMessage("最终计划"));
        model.reply(new AssistantMessage("主助手汇总"));
        resumePlanner(store.workflow);

        assertEquals(List.of(WorkflowNodeStatus.RUNNING, WorkflowNodeStatus.WAITING, WorkflowNodeStatus.RUNNING,
                WorkflowNodeStatus.COMPLETED), nodeStatuses());
        assertEquals(List.of("ask"), events.stream()
                .filter(event -> event.getEventType() == AgentEventType.TOOL_COMPLETED)
                .filter(event -> visit.equals(event.getToolCall().getVisitId()))
                .map(event -> event.getToolCall().getToolCallId()).toList());
        assertEquals(List.of("tail"), events.stream()
                .filter(event -> event.getEventType() == AgentEventType.TOOL_SKIPPED)
                .filter(event -> visit.equals(event.getToolCall().getVisitId()))
                .map(event -> event.getToolCall().getToolCallId()).toList());
        for (AgentEvent event : events) {
            if (event.getEventType() == AgentEventType.WORKFLOW_NODE) {
                assertEquals(visit, event.getNode().visitId());
                assertEquals("plan", event.getNode().nodeId());
                assertEquals(store.workflow.instanceId(), event.getNode().instanceId());
                assertNull(event.getNode().output());
            }
            if (event.getToolCall() != null) {
                String id = event.getToolCall().getToolCallId();
                String expectedVisit = List.of("ask", "tail").contains(id) ? visit : null;
                assertEquals(expectedVisit, event.getToolCall().getVisitId());
            }
        }
        assertTrue(events.stream().noneMatch(event -> "内部计划".equals(event.getText())));
    }

    private List<WorkflowNodeStatus> nodeStatuses() {
        return events.stream().filter(event -> event.getEventType() == AgentEventType.WORKFLOW_NODE)
                .map(event -> event.getNode().status()).toList();
    }

    @Test
    void resumedSubAgentCountsIterationsFromZeroInMemoryEachRun() {
        plannerGraph(agent.forNode("planner"));
        model.reply(batch(start()));
        chat("需求");

        for (int index = 0; index < 60; index++) {
            model.reply(batch(echo("pre-" + index)));
        }
        model.reply(batch(ask()));
        confirmWorkflow("r2");
        assertEquals("WAITING", store.workflowStatus);

        for (int index = 0; index < 60; index++) {
            model.reply(batch(echo("post-" + index)));
        }
        model.reply(new AssistantMessage("子代理完成"));
        model.reply(new AssistantMessage("主代理总结"));
        resumePlanner(store.workflow);

        assertEquals(ConversationRunStatus.COMPLETED, store.status);
        assertEquals("COMPLETED", store.workflowStatus);
        assertEquals("主代理总结", store.answer.getText());
    }

    @Test
    void mismatchedAgentDoesNotResume() {
        pausePlanner();
        int requestsBeforeResume = model.requests.size();
        WorkflowSnapshot saved = store.workflow;
        WorkflowSnapshot mismatch = saved.withPausedAgent("other-agent", saved.pausedAgent().agentState(), saved.variables());

        resumePlanner(mismatch);

        assertEquals(requestsBeforeResume, model.requests.size());
        assertEquals(ConversationRunStatus.FAILED, store.status);
        assertTrue(store.writes.stream().noneMatch(w -> w.startsWith("ask/")));
    }

    @Test
    void interruptingAskUserOrWorkflowSkipsTrailingCallsInSameBatch() {
        java.util.concurrent.atomic.AtomicInteger trailingExecutions = new java.util.concurrent.atomic.AtomicInteger();
        AgentHooks hooks = new AgentHooks(List.of());
        ToolExecutor executor = new ToolExecutor(new DefaultToolExecutionExceptionProcessor(false), hooks,
                List.of((state, call, ctx, next) -> {
                    if ("write_action".equals(call.name())) trailingExecutions.incrementAndGet();
                    return next.apply(call);
                }));
        WorkflowGraph graph = new WorkflowGraph("demo", 1);
        graph.addActionNode("done", ctx -> ctx.variables().put("result", "工作流完成"));
        graph.addEdge(WorkflowGraph.START, "done");
        graph.addEdge("done", WorkflowGraph.END);
        ReactAgent customAgent = new ReactAgent("assistant", "规则", new ModelStreamCaller(model, List.of()), hooks, executor,
                () -> Stream.of(new NamedStubToolCallback("echo"), new NamedStubToolCallback("write_action"),
                        new AskUserTool(), new StartWorkflowTool(Map.of("demo", "演示"))));
        runtime = new ChatRuntime(Optional.of(customAgent), new WorkflowRunner(store, List.of(graph)), store);

        model.reply(batch(echo("first"), ask(), new ToolCall("tail-1", "function", "write_action", "{}")));
        chat("开始");
        assertEquals(0, trailingExecutions.get());

        model.reply(batch(start(), new ToolCall("tail-2", "function", "write_action", "{}")));
        resume("确认", null);
        assertEquals(0, trailingExecutions.get());
        assertNull(store.workflow);

        model.reply(new AssistantMessage("全部完成"));
        confirmWorkflow("r3");

        assertEquals(0, trailingExecutions.get());
        ToolResponseMessage afterAsk = (ToolResponseMessage) model.requests.get(1).getInstructions().get(3);
        assertEquals(List.of("first", "ask", "tail-1"), afterAsk.getResults().stream().map(ToolResultPart::id).toList());
        assertEquals("true", afterAsk.getResults().get(2).attributes().get(ConversationTranscript.TOOL_SKIPPED));
        ToolResponseMessage afterWf = (ToolResponseMessage) model.requests.get(2).getInstructions().get(5);
        assertEquals(List.of("start", "tail-2"), afterWf.getResults().stream().map(ToolResultPart::id).toList());
        assertEquals("true", afterWf.getResults().get(1).attributes().get(ConversationTranscript.TOOL_SKIPPED));
    }

    @Test
    void rejectingOrModifyingStartWorkflowSkipsTrailingToolsWithoutCreatingWorkflowInstance() {
        java.util.concurrent.atomic.AtomicInteger preExecutions = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger tailExecutions = new java.util.concurrent.atomic.AtomicInteger();
        AgentHooks hooks = new AgentHooks(List.of());
        ToolExecutor executor = new ToolExecutor(new DefaultToolExecutionExceptionProcessor(false), hooks,
                List.of((state, call, ctx, next) -> {
                    if ("pre".equals(call.id())) preExecutions.incrementAndGet();
                    if ("tail".equals(call.id())) tailExecutions.incrementAndGet();
                    return next.apply(call);
                }));
        WorkflowGraph graph = new WorkflowGraph("demo", 1);
        graph.addActionNode("done", ctx -> fail("用户未确认时不得进入工作流"));
        graph.addEdge(WorkflowGraph.START, "done");
        graph.addEdge("done", WorkflowGraph.END);
        ReactAgent customAgent = new ReactAgent("assistant", "规则", new ModelStreamCaller(model, List.of()), hooks, executor,
                () -> Stream.of(new NamedStubToolCallback("echo"), new AskUserTool(),
                        new StartWorkflowTool(Map.of("demo", "演示"))));
        runtime = new ChatRuntime(Optional.of(customAgent), new WorkflowRunner(store, List.of(graph)), store);

        model.reply(batch(echo("pre"), start(), echo("tail")));
        chat("开始");
        assertEquals(1, preExecutions.get());
        assertEquals(0, tailExecutions.get());
        assertNull(store.workflow);
        assertFalse(store.checkpoint.inWorkflow());
        assertEquals(StartWorkflowTool.QUESTION_KIND, store.checkpoint.pendingQuestion().questionKind());

        model.reply(new AssistantMessage("已按你的意见调整为近7天，暂不启动工作流"));
        resume("确认启动工作流，但改成近7天", null);

        assertEquals(1, preExecutions.get());
        assertEquals(0, tailExecutions.get());
        assertNull(store.workflow);
        assertFalse(store.checkpoint.inWorkflow());
        assertNull(store.checkpoint.getPendingToolBatch());
        assertEquals("已按你的意见调整为近7天，暂不启动工作流", store.answer.getText());
        ToolResponseMessage receipts = (ToolResponseMessage) model.requests.get(1).getInstructions().get(3);
        assertEquals(List.of("pre", "start", "tail"), receipts.getResults().stream().map(ToolResultPart::id).toList());
        assertEquals("用户未允许进入工作流，用户回复：确认启动工作流，但改成近7天",
                receipts.getResults().get(1).toToolResponse().responseData());
        assertEquals("true", receipts.getResults().get(2).attributes().get(ConversationTranscript.TOOL_SKIPPED));
    }

    @Test
    void resumedWorkflowPauseDoesNotRepeatOriginRunAssistantPreface() {
        WorkflowGraph graph = new WorkflowGraph("demo", 1);
        graph.addHumanNode("review", ctx -> new PendingQuestion("rev-1", "请选择口径", List.of()),
                (ctx, ans) -> ctx.variables().put("result", ans));
        graph.addEdge(WorkflowGraph.START, "review");
        graph.addEdge("review", WorkflowGraph.END);
        runtime = new ChatRuntime(Optional.of(agent), new WorkflowRunner(store, List.of(graph)), store);

        model.reply(AssistantMessage.builder().content("我先为你启动流程。").toolCalls(List.of(start())).build());
        chat("开始");
        assertTrue(store.answer.getText().startsWith("我先为你启动流程。\n"));
        assertTrue(store.answer.getText().contains("demo"));

        confirmWorkflow("r2");
        assertEquals("请选择口径", store.answer.getText());
    }

    @Test
    void mainAgentCanAskUserDuringSummary() {
        WorkflowGraph graph = new WorkflowGraph("demo", 1);
        graph.addActionNode("done", ctx -> ctx.variables().put("result", "草稿已提交"));
        graph.addEdge(WorkflowGraph.START, "done");
        graph.addEdge("done", WorkflowGraph.END);
        runtime = new ChatRuntime(Optional.of(agent), new WorkflowRunner(store, List.of(graph)), store);

        model.reply(batch(start()));
        chat("建模型");

        model.reply(batch(ask()));
        confirmWorkflow("r2");

        assertEquals("COMPLETED", store.workflowStatus);
        assertFalse(store.checkpoint.inWorkflow());
        assertEquals("ask", store.checkpoint.pendingQuestion().toolCallId());
    }

    @Test
    void mainAgentCanStartAnotherWorkflowDuringSummaryAfterSecondConfirmation() {
        WorkflowGraph graph = new WorkflowGraph("demo", 1);
        graph.addActionNode("done", ctx -> ctx.variables().put("result", "阶段已完成"));
        graph.addEdge(WorkflowGraph.START, "done");
        graph.addEdge("done", WorkflowGraph.END);
        runtime = new ChatRuntime(Optional.of(agent), new WorkflowRunner(store, List.of(graph)), store);

        model.reply(batch(start()));
        chat("建模型");
        assertNull(store.workflow);

        model.reply(batch(new ToolCall("start-2", "function", StartWorkflowTool.NAME,
                "{\"workflow\":\"demo\",\"request\":\"二阶段需求\"}")));
        confirmWorkflow("r2");
        assertEquals("COMPLETED", store.workflowStatus);
        assertFalse(store.checkpoint.inWorkflow());
        assertEquals("start-2", store.checkpoint.pendingQuestion().toolCallId());

        model.reply(new AssistantMessage("两阶段全部完成"));
        confirmWorkflow("r3");

        assertEquals(ConversationRunStatus.COMPLETED, store.status);
        assertEquals("COMPLETED", store.workflowStatus);
        assertEquals("两阶段全部完成", store.answer.getText());
        assertEquals(3, model.requests.size());
        assertTrue(store.writes.stream().anyMatch(w -> w.startsWith("start/")));
        assertTrue(store.writes.stream().anyMatch(w -> w.startsWith("start-2/")));
    }

    @Test
    void consecutiveAgentAndHumanPausesDoNotReusePreviousAnswer() {
        WorkflowGraph graph = new WorkflowGraph("demo", 1);
        graph.addAgentNode("spec", agent.forNode("spec"), "分析：{request}", "spec");
        graph.addHumanNode("review", ctx -> new PendingQuestion("rev-1", "审阅：" + ctx.variables().get("spec"), List.of()),
                (ctx, ans) -> ctx.variables().put("result", "提交：" + ans));
        graph.addEdge(WorkflowGraph.START, "spec");
        graph.addEdge("spec", "review");
        graph.addEdge("review", WorkflowGraph.END);
        runtime = new ChatRuntime(Optional.of(agent), new WorkflowRunner(store, List.of(graph)), store);

        model.reply(batch(start()));
        chat("需求");

        model.reply(batch(ask()));
        confirmWorkflow("r2");
        assertEquals("ask", store.workflow.pendingQuestion().toolCallId());
        assertEquals("ask", store.checkpoint.pendingQuestion().toolCallId());

        model.reply(new AssistantMessage("口径已确认"));
        resumeInRun("r3", "含税口径", store.workflow.withVersion(1));

        assertEquals("WAITING", store.workflowStatus);
        assertEquals("rev-1", store.workflow.pendingQuestion().toolCallId());
        assertEquals("rev-1", store.checkpoint.pendingQuestion().toolCallId());
    }

    @Test
    void workflowPausesAndResumesTheSameVisitThenReturnsControlToMainAgent() {
        pausePlanner();

        assertNotNull(store.workflow);
        assertEquals("ask", store.workflow.pendingQuestion().toolCallId());
        assertEquals("ask", store.checkpoint.pendingQuestion().toolCallId());
        assertEquals(store.workflow.pendingQuestion(), events.get(events.size() - 1).getPendingQuestion());
        assertEquals(1L, store.workflow.instanceVersion());
        assertNotSame(states.get(1), store.workflow.pausedAgent().agentState());
        assertTrue(store.checkpoint.inWorkflow());
        assertNull(store.checkpoint.getPendingToolBatch().pendingQuestion());
        assertEquals("start", events.get(events.size() - 1).getPendingToolCallId());
        ToolCallingChatOptions nodeOptions = (ToolCallingChatOptions) model.requests.get(1).getOptions();
        assertTrue(nodeOptions.getToolCallbacks().stream().noneMatch(t -> t.getToolDefinition().name().equals(StartWorkflowTool.NAME)));
        assertTrue(model.requests.get(1).getUserMessage().getText().contains("确认需求"));

        WorkflowSnapshot claimed = store.workflow.withVersion(store.workflow.instanceVersion() + 1);
        model.reply(new AssistantMessage("最终结果"));
        model.reply(new AssistantMessage("主助手汇总：最终结果"));
        resumePlanner(claimed);

        assertEquals("主助手汇总：最终结果", store.answer.getText());
        assertEquals("COMPLETED", store.workflowStatus);
        assertFalse(store.checkpoint.inWorkflow());
        assertNull(store.checkpoint.getActiveWorkflow());
        assertTrue(store.writes.stream().anyMatch(w -> w.startsWith("start/") && w.endsWith("/r1/1")));
        assertTrue(store.writes.stream().anyMatch(w -> w.startsWith("last/") && w.endsWith("/r1/1")));
        assertEquals("确认需求", store.workflow.variables().get("request"));
        assertEquals("最终结果", store.workflow.variables().get("result"));
        assertTrue(knowledgeQueries.isEmpty());
    }

    @Test
    void invalidControlArgumentsBecomeErrorReceiptsAndTheBatchContinues() {
        model.reply(batch(new ToolCall("blank", "function", AskUserTool.NAME, "{\"question\":\"  \"}"),
                new ToolCall("missing", "function", StartWorkflowTool.NAME, "{\"workflow\":\"missing\",\"request\":\"x\"}"),
                new ToolCall("invalid", "function", AskUserTool.NAME, "{invalid-json"), echo("last")));
        model.reply(new AssistantMessage("完成"));
        chat("开始");

        ToolResponseMessage results = (ToolResponseMessage) model.requests.get(1).getInstructions().get(3);
        assertEquals(List.of(true, true, true, false), results.getResults().stream().map(ToolResultPart::isError).toList());
        assertEquals(List.of("assistant/1/1", "blank/2/1/r1/1", "missing/3/1/r1/1", "invalid/4/1/r1/1",
                "last/5/1/r1/1", "finish/6/2"), store.writes);
        assertEquals(ConversationRunStatus.COMPLETED, store.status);
    }

    @Test
    void nodeRestrictionsPreserveToolOrderAndLeaveTheParentUntouched() {
        ReactAgent restricted = agent.forNode("reader", AskUserTool.NAME, SearchKnowledgeTool.NAME);
        runtime = new ChatRuntime(Optional.of(restricted), new WorkflowRunner(store, List.of()), store);
        model.reply(new AssistantMessage("好"));
        chat("范围");
        ToolCallingChatOptions options = (ToolCallingChatOptions) model.requests.get(0).getOptions();
        assertTrue(catalogLoads.isEmpty());
        assertTrue(knowledgeQueries.isEmpty());
        assertEquals(List.of("echo"), options.getToolCallbacks().stream().map(t -> t.getToolDefinition().name()).toList());

        runtime = new ChatRuntime(Optional.of(agent), new WorkflowRunner(store, List.of()), store);
        model.reply(new AssistantMessage("好"));
        chat("范围");
        ToolCallingChatOptions parent = (ToolCallingChatOptions) model.requests.get(1).getOptions();
        assertEquals(tools, parent.getToolCallbacks().subList(0, tools.size()));
        assertInstanceOf(SearchKnowledgeTool.class, parent.getToolCallbacks().get(tools.size()));
    }

    @Test
    void linksActiveWorkflowSnapshotDuringExecutionAndSwitchesAcrossSequentialSingleNodeWorkflows() {
        List<WorkflowSnapshot> observedSnapshotsDuringNodeRun = new ArrayList<>();
        List<AgentLoopState> activeRootHolder = new ArrayList<>();
        ReactAgent root = new ReactAgent("assistant", "主助手提示词",
                new ModelStreamCaller(model, List.of()),
                new AgentHooks(List.of()),
                new ToolExecutor(new DefaultToolExecutionExceptionProcessor(false), new AgentHooks(List.of()), List.of()),
                () -> Stream.of(new NamedStubToolCallback("echo"), new NamedStubToolCallback("memory_upsert"),
                        new AskUserTool(),
                        new StartWorkflowTool(Map.of("repo-explorer", "仓库", "data-explorer", "数据"))));

        WorkflowGraph first = new WorkflowGraph("repo-explorer", 1);
        ReactAgent repoNode = root.forNodeWithTools("repo-node", "专注仓库探查",
                Set.of("echo", "memory_upsert", StartWorkflowTool.NAME, AskUserTool.NAME));
        first.addAgentNode("explore", repoNode, "{request}", "result",
                context -> observedSnapshotsDuringNodeRun.add(activeRootHolder.get(0).getActiveWorkflow()));
        first.showNodeOutput("explore", "result");
        first.addEdge(WorkflowGraph.START, "explore");
        first.addEdge("explore", WorkflowGraph.END);

        WorkflowGraph second = new WorkflowGraph("data-explorer", 1);
        ReactAgent dataNode = root.forNodeWithTools("data-node", "专注数据探查", Set.of("echo"));
        second.addAgentNode("explore", dataNode, "{request}", "result",
                context -> observedSnapshotsDuringNodeRun.add(activeRootHolder.get(0).getActiveWorkflow()));
        second.showNodeOutput("explore", "result");
        second.addEdge(WorkflowGraph.START, "explore");
        second.addEdge("explore", WorkflowGraph.END);

        runtime = new ChatRuntime(Optional.of(root), new WorkflowRunner(store, List.of(first, second)), store);

        model.reply(batch(new ToolCall("w1", "function", StartWorkflowTool.NAME,
                "{\"workflow\":\"repo-explorer\",\"request\":\"仅探查订单模型路径\"}")));
        chat("帮我查仓库模型、核对行数再写报告");
        assertFalse(store.checkpoint.inWorkflow());
        assertEquals("w1", store.checkpoint.pendingQuestion().toolCallId());

        model.reply(new AssistantMessage("找到 models/orders.sql"));
        model.reply(batch(new ToolCall("w2", "function", StartWorkflowTool.NAME,
                "{\"workflow\":\"data-explorer\",\"request\":\"仅核对订单表行数\"}")));
        AgentLoopState r2State = store.restoreChat();
        activeRootHolder.add(r2State);
        runtime.run(new AcceptedRun(new RunContext(identity, "s", "r2", Map.of()), r2State),
                " 确认启动工作流 ", events::add);
        assertNull(r2State.getActiveWorkflow());
        assertEquals("w2", store.checkpoint.pendingQuestion().toolCallId());

        model.reply(new AssistantMessage("共 1200 行"));
        model.reply(new AssistantMessage("综合结论已就绪"));
        AgentLoopState r3State = store.restoreChat();
        activeRootHolder.set(0, r3State);
        runtime.run(new AcceptedRun(new RunContext(identity, "s", "r3", Map.of()), r3State),
                StartWorkflowTool.CONFIRM_REPLY, events::add);

        assertEquals(2, observedSnapshotsDuringNodeRun.size());
        assertNotNull(observedSnapshotsDuringNodeRun.get(0));
        assertNotNull(observedSnapshotsDuringNodeRun.get(1));
        assertEquals("repo-explorer", observedSnapshotsDuringNodeRun.get(0).workflowName());
        assertEquals("data-explorer", observedSnapshotsDuringNodeRun.get(1).workflowName());
        assertNotEquals(observedSnapshotsDuringNodeRun.get(0).instanceId(), observedSnapshotsDuringNodeRun.get(1).instanceId());
        assertFalse(store.checkpoint.inWorkflow());
        assertNull(store.checkpoint.getActiveWorkflow());
        assertNull(store.checkpoint.activeWorkflowInstanceId());

        assertEquals("专注仓库探查", model.requests.get(1).getInstructions().get(0).getText());
        assertEquals("仅探查订单模型路径", model.requests.get(1).getUserMessage().getText());
        ToolCallingChatOptions firstNodeOptions = (ToolCallingChatOptions) model.requests.get(1).getOptions();
        List<String> firstNodeTools = firstNodeOptions.getToolCallbacks().stream()
                .map(callback -> callback.getToolDefinition().name()).sorted().toList();
        assertEquals(List.of("ask_user", "echo"), firstNodeTools);
    }

    @Test
    void workflowRunnerRejectsDuplicateWorkflowNames() {
        WorkflowGraph first = new WorkflowGraph("dup", 1);
        WorkflowGraph second = new WorkflowGraph("dup", 2);
        assertThrows(IllegalArgumentException.class, () -> new WorkflowRunner(store, List.of(first, second)));
    }

    private static AssistantMessage batch(ToolCall... calls) {
        return AssistantMessage.builder().toolCalls(List.of(calls)).build();
    }

    private static ToolCall echo(String id) {
        return new ToolCall(id, "function", "echo", "{}");
    }

    private static ToolCall ask() {
        return new ToolCall("ask", "function", "ask_user", "{\"question\":\"继续吗？\"}");
    }
}
