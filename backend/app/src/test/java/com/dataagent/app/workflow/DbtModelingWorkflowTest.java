package com.dataagent.app.workflow;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.account.AccountToolContext;
import com.dataagent.model.agent.AcceptedRun;
import com.dataagent.model.agent.AgentEvent;
import com.dataagent.model.agent.AgentEventType;
import com.dataagent.model.agent.AgentToolCall;
import com.dataagent.model.agent.RunContext;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.git.GitChangeSet;
import com.dataagent.model.git.GitChangeSetStatus;
import com.dataagent.model.git.GitFileChange;
import com.dataagent.model.persistence.ConversationRunStatus;
import com.dataagent.model.tool.AgentTool;
import com.dataagent.model.tool.ToolReceiptResult;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.runtime.agent.ChatRuntime;
import com.dataagent.runtime.agent.ModelStreamCaller;
import com.dataagent.runtime.agent.ReactAgent;
import com.dataagent.runtime.hook.AgentHooks;
import com.dataagent.runtime.interceptor.ModelInterceptor;
import com.dataagent.runtime.interceptor.ToolInterceptor;
import com.dataagent.runtime.toolexecutor.ToolExecutor;
import com.dataagent.runtime.workflow.WorkflowRunner;
import com.dataagent.tool.chat.AskUserTool;
import com.dataagent.tool.git.GitChangeSetService;
import com.dataagent.tool.git.GitCommitTool;
import com.dataagent.tool.git.GitDiffTool;
import com.dataagent.tool.git.GitCreateTool;
import com.dataagent.tool.git.GitDeleteTool;
import com.dataagent.tool.git.GitEditTool;
import com.dataagent.tool.git.GitToolContext;
import com.dataagent.tool.git.GiteaClient;
import com.dataagent.tool.ods.OdsQueryTool;
import com.dataagent.tool.workflow.StartWorkflowTool;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.execution.DefaultToolExecutionExceptionProcessor;
import reactor.core.publisher.Flux;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DbtModelingWorkflowTest {

    private final UUID userId = UUID.randomUUID();
    private final AccountIdentity identity = new AccountIdentity(userId);
    private final String sessionId = "dbt-session";
    private final InMemoryGitChangeSetRepository repository = new InMemoryGitChangeSetRepository();
    private final WorkflowTestRunExecutionStore store = new WorkflowTestRunExecutionStore();
    private final List<AgentEvent> events = new ArrayList<>();
    private final List<List<String>> availableTools = new ArrayList<>();
    private final List<Prompt> prompts = new ArrayList<>();

    @Test
    void failedCreateReachesModelAndUiAsAnErrorThenCorrectedCreateWritesTheDraft() throws Exception {
        try (StubGiteaCommitServer server = new StubGiteaCommitServer()) {
            GitChangeSetService changes = new GitChangeSetService(repository, new GiteaClient(server.apiUrl()));
            Queue<AssistantMessage> script = new ArrayDeque<>(List.of(
                    toolCall("start", StartWorkflowTool.NAME, "{\"workflow\":\"dbt-modeling\",\"request\":\"新建 dbt 项目\"}"),
                    new AssistantMessage("新建 dbt 项目"),
                    new AssistantMessage("创建 dbt_project.yml"),
                    toolCall("missing", "git_create", """
                            {"path":"dbt_project.yml"}
                            """),
                    toolCall("fixed", "git_create", """
                            {"path":"dbt_project.yml","content":"name: orders\\n"}
                            """),
                    new AssistantMessage("已创建项目配置")));
            ChatRuntime runtime = buildRuntime(script, changes, new GitCommitTool(changes), List.of(),
                    new GitCreateTool(changes), new GitEditTool(changes), new GitDeleteTool(changes));

            runTurn(runtime, "r1", "新建 dbt 项目");
            assertFalse(store.checkpoint.inWorkflow());
            assertNull(store.workflow);
            assertEquals(StartWorkflowTool.QUESTION_KIND, store.checkpoint.pendingQuestion().questionKind());

            runTurn(runtime, "r1-confirm", StartWorkflowTool.CONFIRM_REPLY);
            assertTrue(store.checkpoint.inWorkflow());
            assertNotNull(store.checkpoint.getActiveWorkflow());

            for (String name : List.of("git_create", "git_edit", "git_delete")) {
                assertFalse(availableTools.get(1).contains(name), name);
                assertFalse(availableTools.get(2).contains(name), name);
                assertTrue(availableTools.get(3).contains(name), name);
            }
            List<AgentToolCall> edits = events.stream().filter(event -> event.getEventType() == AgentEventType.TOOL_COMPLETED)
                    .map(AgentEvent::getToolCall).filter(call -> "git_create".equals(call.getToolName())).toList();
            assertEquals(List.of(true, false), edits.stream().map(AgentToolCall::isToolExecutionFailed).toList());
            ToolResultPart failure = prompts.stream().flatMap(prompt -> prompt.getInstructions().stream())
                    .filter(ToolResponseMessage.class::isInstance).map(ToolResponseMessage.class::cast)
                    .flatMap(message -> message.getResults().stream())
                    .filter(result -> "missing".equals(result.id())).findFirst().orElseThrow();
            assertTrue(failure.isError());
            String body = failure.toToolResponse().responseData();
            assertEquals(edits.get(0).getResultText(), body);
            assertEquals("INVALID_ARGUMENT", JsonMapper.shared().readTree(body).path("code").asString());
            assertEquals("name: orders\n", repository.find(userId, sessionId).orElseThrow()
                    .getFileChangesByPath().get("dbt_project.yml").currentContent());
            assertEquals("review", store.workflow.nodeId());
        }
    }

    @Test
    void unknownCommitRoutesToConfirmCommitAndLoopsLookupUntilCommitted() throws Exception {
        GitChangeSet draft = createDraft();
        repository.save(userId, draft);
        try (StubGiteaCommitServer server = new StubGiteaCommitServer()) {
            GitChangeSetService changeSetService = new GitChangeSetService(repository, new GiteaClient(server.apiUrl()));
            GitCommitTool commitTool = new GitCommitTool(changeSetService);
            Queue<AssistantMessage> script = new ArrayDeque<>(List.of(
                    toolCall("start", StartWorkflowTool.NAME, "{\"workflow\":\"dbt-modeling\",\"request\":\"改订单模型\"}"),
                    new AssistantMessage("需求：订单模型"),
                    new AssistantMessage("计划：改 orders.sql"),
                    new AssistantMessage("草稿已完成"),
                    new AssistantMessage("当前草稿会改动 orders.sql。"),
                    new AssistantMessage("还没有收到确定的提交结果。"),
                    new AssistantMessage("主助手总结：已提交")));
            ChatRuntime runtime = buildRuntime(script, changeSetService, commitTool, List.of());

            runTurn(runtime, "r1", "改订单模型");
            assertFalse(store.checkpoint.inWorkflow());
            assertNull(store.workflow);

            runTurn(runtime, "r1-confirm", StartWorkflowTool.CONFIRM_REPLY);
            assertEquals("WAITING", store.workflowStatus);
            assertTrue(store.checkpoint.inWorkflow());
            assertNotNull(store.checkpoint.getActiveWorkflow());
            assertEquals("review", store.workflow.nodeId());
            PendingQuestion reviewQ = store.workflow.pendingQuestion();
            assertTrue(reviewQ.allowedActions().contains("commit"));

            runTurn(runtime, "review-question", "提交当前草稿会修改哪些文件？");
            assertEquals("review", store.workflow.nodeId());
            assertEquals("WAITING", store.workflowStatus);
            assertTrue(store.answer.getText().contains("当前草稿会改动 orders.sql。"));
            assertTrue(availableTools.get(availableTools.size() - 1).isEmpty());
            assertNull(store.workflow.variables().get("approval"));
            assertEquals(reviewQ.allowedActions(), store.workflow.pendingQuestion().allowedActions());
            assertNotEquals(reviewQ.toolCallId(), store.workflow.pendingQuestion().toolCallId());

            replyWithText(runtime, "r2", "提交当前草稿");
            assertEquals("WAITING", store.workflowStatus);
            assertEquals("confirmCommit", store.workflow.nodeId());
            String firstConfirmVisitId = store.workflow.nodeVisitId();
            PendingQuestion firstLookupQ = store.workflow.pendingQuestion();
            assertEquals(List.of("lookupCommit"), firstLookupQ.allowedActions());

            replyWithText(runtime, "lookup-question", "为什么还不能确认？");
            assertEquals("confirmCommit", store.workflow.nodeId());
            assertTrue(store.answer.getText().contains("还没有收到确定的提交结果。"));
            assertEquals(firstLookupQ.allowedActions(), store.workflow.pendingQuestion().allowedActions());
            replyWithText(runtime, "r3", "查询提交结果");
            assertEquals("WAITING", store.workflowStatus);
            assertEquals("confirmCommit", store.workflow.nodeId());
            assertNotEquals(firstConfirmVisitId, store.workflow.nodeVisitId());
            PendingQuestion secondLookupQ = store.workflow.pendingQuestion();
            assertNotEquals(firstLookupQ.toolCallId(), secondLookupQ.toolCallId());

            replyWithText(runtime, "r4", "查询提交结果");
            assertEquals("COMPLETED", store.workflowStatus);
            assertEquals(ConversationRunStatus.COMPLETED, store.status);
            assertFalse(store.checkpoint.inWorkflow());
            assertNull(store.checkpoint.getActiveWorkflow());
            assertEquals("主助手总结：已提交", store.answer.getText());
            assertNull(store.workflow.variables().get("approval"));
            assertTrue(String.valueOf(store.workflow.variables().get("result")).contains(StubGiteaCommitServer.COMMIT_SHA));
        }
    }

    private void replyWithText(ChatRuntime runtime, String runId, String text) {
        runTurn(runtime, runId, text);
    }

    @Test
    void odsSourceRequiredInPlanStopsBatchDisablesRootToolsAndRoutesToEnd() {
        GitChangeSetService changeSetService = new GitChangeSetService(repository, new GiteaClient("http://127.0.0.1:1/api/v1"));
        GitCommitTool commitTool = new GitCommitTool(changeSetService);
        ToolInterceptor stubOds = (state, call, toolContext, next) -> {
            if (OdsQueryTool.NAME.equals(call.name())) {
                return new ToolReceiptResult(new ToolResultPart(call.id(), call.name(),
                        List.of(TextPart.of("未选择上游数据源")), true, null, Map.of("odsError", "ODS_SOURCE_REQUIRED")));
            }
            return next.apply(call);
        };
        Queue<AssistantMessage> script = new ArrayDeque<>(List.of(
                AssistantMessage.builder().toolCalls(List.of(
                        new ToolCall("start", "function", StartWorkflowTool.NAME, "{\"workflow\":\"dbt-modeling\",\"request\":\"核实订单\"}"),
                        new ToolCall("ask-after", "function", AskUserTool.NAME, "{\"question\":\"不会被执行\"}"))).build(),
                new AssistantMessage("需求：订单表"),
                AssistantMessage.builder().toolCalls(List.of(
                        new ToolCall("ods", "function", OdsQueryTool.NAME, "{\"sql\":\"SHOW TABLES\"}"),
                        new ToolCall("ask-sub", "function", AskUserTool.NAME, "{\"question\":\"子节点后续跳过\"}"))).build(),
                new AssistantMessage("请先在输入框选择数据源后再继续")));
        ChatRuntime runtime = buildRuntime(script, changeSetService, commitTool, List.of(new DbtOdsStopInterceptor(), stubOds));

        runTurn(runtime, "r1", "核实订单");
        assertFalse(store.checkpoint.inWorkflow());
        assertNull(store.workflow);

        runTurn(runtime, "r1-confirm", StartWorkflowTool.CONFIRM_REPLY);

        assertEquals("COMPLETED", store.workflowStatus);
        assertEquals(ConversationRunStatus.COMPLETED, store.status);
        assertFalse(store.checkpoint.inWorkflow());
        assertNull(store.checkpoint.getActiveWorkflow());
        assertEquals("请先在输入框选择数据源后再继续", store.answer.getText());
        assertTrue(String.valueOf(store.workflow.variables().get("result")).contains("本会话未选择上游数据源"));
        assertEquals(2, events.stream().filter(e -> e.getEventType() == AgentEventType.TOOL_SKIPPED).count());
        ToolCallingChatOptions finalOptions = (ToolCallingChatOptions) prompts.get(prompts.size() - 1).getOptions();
        assertTrue(finalOptions.getToolCallbacks().isEmpty());
    }

    private ChatRuntime buildRuntime(Queue<AssistantMessage> script, GitChangeSetService changeSetService,
            GitCommitTool commitTool, List<ToolInterceptor> interceptors, AgentTool... extraTools) {
        AgentHooks hooks = new AgentHooks(List.of());
        ToolExecutor executor = new ToolExecutor(new DefaultToolExecutionExceptionProcessor(false), hooks, interceptors);
        ModelInterceptor scripted = (account, state, tools, attributes, prompt, next) -> {
            availableTools.add(List.copyOf(tools.keySet()));
            prompts.add(prompt);
            return Flux.just(new ChatResponse(List.of(new Generation(script.remove()))));
        };
        GitDiffTool diffTool = new GitDiffTool(changeSetService);
        DbtModelingWorkflow workflow = new DbtModelingWorkflow(repository, diffTool, commitTool);
        AgentTool odsStub = new StubAgentTool(OdsQueryTool.NAME);
        ReactAgent root = new ReactAgent("assistant", "规则",
                new ModelStreamCaller(prompt -> {
                    throw new AssertionError("不应调用外部模型");
                }, List.of(scripted)),
                hooks, executor,
                () -> Stream.concat(Stream.of(new StartWorkflowTool(Map.of(DbtModelingWorkflow.NAME, "建模")),
                        new AskUserTool(), odsStub), Stream.of(extraTools)));
        return new ChatRuntime(Optional.of(root), new WorkflowRunner(store, List.of(workflow.build(root))), store);
    }

    private void runTurn(ChatRuntime runtime, String runId, String message) {
        AccountToolContext account = new AccountToolContext(userId, "org/repo", "test-token", 1L, null);
        AcceptedRun accepted = new AcceptedRun(
                new RunContext(identity, sessionId, runId, Map.of(AccountToolContext.TOOL_CONTEXT_KEY, account,
                        GitToolContext.CONTEXT_KEY, new GitToolContext(account, sessionId, null))),
                store.claimWaitingChat());
        runtime.run(accepted, message, events::add);
    }

    private GitChangeSet createDraft() {
        GitChangeSet draft = new GitChangeSet();
        draft.setChangeSetId("cs-1");
        draft.setSessionId(sessionId);
        draft.setRepositoryName("org/repo");
        draft.setBranchName("dbt-dev");
        draft.setBaseCommitSha(StubGiteaCommitServer.BASE_SHA);
        draft.setStatus(GitChangeSetStatus.DRAFT);
        draft.getFileChangesByPath().put("models/orders.sql", new GitFileChange(null, null, "select 1"));
        return draft;
    }

    private static AssistantMessage toolCall(String id, String name, String arguments) {
        return AssistantMessage.builder().toolCalls(List.of(new ToolCall(id, "function", name, arguments))).build();
    }
}
