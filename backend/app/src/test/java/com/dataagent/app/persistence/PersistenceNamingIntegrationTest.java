package com.dataagent.app.persistence;

import com.alibaba.fastjson2.JSON;
import com.dataagent.model.knowledge.KnowledgeDocumentVersion;
import com.dataagent.model.knowledge.KnowledgeSyncTarget;
import com.dataagent.app.workflow.DbtModelingWorkflow;
import com.dataagent.model.account.AccountToolContext;
import com.dataagent.model.knowledge.KnowledgeSearchHit;
import com.dataagent.tool.git.GitCommitTool;
import com.dataagent.tool.git.GitToolContext;
import com.dataagent.tool.git.GitDiscardTool;
import com.dataagent.tool.git.GitCreateTool;
import com.dataagent.tool.git.GitDeleteTool;
import com.dataagent.tool.git.GitEditTool;
import com.dataagent.tool.knowledge.SearchKnowledgeTool;
import com.dataagent.tool.workflow.StartWorkflowTool;
import com.dataagent.app.knowledge.FeishuKnowledgeService;
import com.dataagent.app.knowledge.FeishuReadException;
import com.dataagent.app.knowledge.FeishuSyncTransactions;
import com.dataagent.app.knowledge.FeishuSyncScheduler;
import com.dataagent.app.knowledge.KnowledgeBaseService;
import com.dataagent.app.knowledge.KnowledgeConflictException;
import com.dataagent.app.knowledge.KnowledgeNotFoundException;
import com.dataagent.app.knowledge.MarkdownDocumentChunker;
import com.dataagent.app.knowledge.RecordingIndexStore;
import com.dataagent.app.knowledge.TestFeishuDocumentClient;
import com.dataagent.model.knowledge.KnowledgeDocumentDetail;
import com.dataagent.model.knowledge.KnowledgeSyncOutcome;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.springframework.dao.DuplicateKeyException;
import com.dataagent.app.account.AccountService;
import com.dataagent.app.api.ChatService;
import com.dataagent.model.agent.AgentEvent;
import com.dataagent.model.agent.AgentEventType;
import com.dataagent.model.agent.AgentLoopState;
import com.dataagent.model.tool.AgentTool;
import com.dataagent.model.tool.ToolBatchOrigin;
import com.dataagent.model.api.ChatRequest;
import com.dataagent.model.config.ChatProperties;
import com.dataagent.persistence.entity.OdsDataSourceEntity;
import com.dataagent.model.ods.*;
import com.dataagent.model.account.AccountException;
import com.dataagent.app.ods.OdsSourceService;


import com.dataagent.app.ods.StarRocksFixture;
import com.dataagent.tool.ods.OdsQueryTool;
import com.dataagent.tool.git.GitChangeSetService;
import com.dataagent.tool.git.GitListTool;
import com.dataagent.tool.git.GitReadTool;
import com.dataagent.tool.git.GitDiffTool;
import com.dataagent.tool.git.GiteaClient;
import com.dataagent.persistence.entity.UserAccountEntity;
import com.dataagent.persistence.entity.UserRepositoryConfigEntity;
import com.dataagent.persistence.entity.WorkflowInstanceEntity;
import com.dataagent.model.git.GitFileChange;
import com.dataagent.model.git.GitCreateBranchRequest;
import com.dataagent.model.git.GitRepositoryBranch;
import com.dataagent.model.git.GitRepositoryException;
import com.dataagent.model.memory.MemoryItem;
import com.dataagent.model.memory.MemoryDeleteArguments;
import com.dataagent.model.memory.MemorySearchResponse;
import com.dataagent.model.memory.MemorySnapshot;
import com.dataagent.model.memory.MemoryUpsertArguments;
import com.dataagent.model.memory.MemoryWriteResponse;
import com.dataagent.model.exception.StaleQuestionReplyException;
import com.dataagent.model.agent.AcceptedRun;
import com.dataagent.tool.chat.AskUserTool;
import com.dataagent.tool.memory.MemoryDeleteTool;
import com.dataagent.tool.memory.MemorySearchTool;
import com.dataagent.tool.memory.MemoryUpsertTool;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import com.dataagent.model.persistence.ConversationRunStatus;
import com.dataagent.model.persistence.ConversationHistoryView;
import com.dataagent.model.persistence.RunMessageCursor;
import com.dataagent.app.AgentApplication;
import com.dataagent.app.conversation.ConversationHistoryQueryService;
import com.dataagent.app.conversation.ConversationSessionService;
import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.PendingToolBatch;
import com.dataagent.model.chat.QuestionReply;
import com.dataagent.runtime.agent.ChatRuntime;
import com.dataagent.runtime.agent.ModelStreamCaller;
import com.dataagent.runtime.agent.ReactAgent;
import com.dataagent.runtime.hook.AgentHooks;
import com.dataagent.runtime.hookImpl.ConversationSummarizerHook;
import com.dataagent.runtime.interceptor.ModelInterceptor;
import com.dataagent.runtime.toolexecutor.ToolExecutor;
import com.dataagent.runtime.workflow.WorkflowRunner;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import reactor.core.publisher.Flux;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolCallPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import com.dataagent.model.git.GitChangeSet;
import com.dataagent.model.git.GitChangeSetRepository;
import com.dataagent.model.workflow.WorkflowPauseCommit;
import com.dataagent.model.workflow.WorkflowNodeStatus;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.persistence.service.*;
import com.dataagent.runtime.persistence.RunExecutionStore;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfSystemProperty(named = "naming.db.tests", matches = "true")
class PersistenceNamingIntegrationTest {

    private ChatRuntime scriptedDbtRuntime(Queue<AssistantMessage> responses) {
        return scriptedDbtRuntime(responses, bean(AgentHooks.class));
    }

    private ChatRuntime scriptedDbtRuntime(Queue<AssistantMessage> responses, AgentHooks hooks) {
        ModelInterceptor scripted = (identity, state, tools, attrs, prompt, next) ->
                Flux.just(new ChatResponse(List.of(new Generation(responses.remove()))));
        ReactAgent root = new ReactAgent("assistant", "数据助手", new ModelStreamCaller(prompt -> fail("外部调用"), List.of(scripted)),
                hooks, bean(ToolExecutor.class), () -> Stream.of(
                        bean(AskUserTool.class), bean(StartWorkflowTool.class), bean(GitCommitTool.class),
                        bean(GitCreateTool.class), bean(GitEditTool.class), bean(GitDeleteTool.class),
                        bean(OdsQueryTool.class), bean(com.dataagent.tool.git.GitDiffTool.class)));
        RunExecutionStore store = bean(RunExecutionStore.class);
        return new ChatRuntime(Optional.of(root), new WorkflowRunner(store,
                List.of(bean(DbtModelingWorkflow.class).build(root))), store);
    }

    @Test void rebindsOnlyAfterCompletion() {
        AccountIdentity owner = new AccountIdentity(createUser());
        String session = UUID.randomUUID().toString();
        String runId = begin(owner, session, "开始", null).context().runId();
        WorkflowInstancePersistenceService workflows = bean(WorkflowInstancePersistenceService.class);
        RunExecutionStore store = bean(RunExecutionStore.class);
        WorkflowSnapshot first = WorkflowSnapshot.start("first", 1, "a", Map.of());
        store.startWorkflowAndRecordRunningNode(owner, session, runId, first);
        store.completeWorkflowAndRecordNodeEvent(owner, runId, first,
                first.nextNode(com.dataagent.runtime.workflow.WorkflowGraph.END, Map.of()),
                first.progress(WorkflowNodeStatus.COMPLETED, null));
        WorkflowSnapshot second = WorkflowSnapshot.start("second", 1, "b", Map.of());
        store.startWorkflowAndRecordRunningNode(owner, session, runId, second);
        assertEquals(second.instanceId(), bean(ChatRunPersistenceService.class).findById(owner.userId(), runId).getWorkflowInstanceId());
        assertEquals("COMPLETED", workflows.findById(owner.userId(), first.instanceId()).getWorkflowStatus());
        store.completeWorkflowAndRecordNodeEvent(owner, runId, second,
                second.nextNode(com.dataagent.runtime.workflow.WorkflowGraph.END, Map.of()),
                second.progress(WorkflowNodeStatus.COMPLETED, null));
        bean(ChatRunPersistenceService.class).finish(owner.userId(), runId, ConversationRunStatus.COMPLETED, null);
    }

    @Test void protectsRunningAndWaitingBindings() {
        AccountIdentity owner = new AccountIdentity(createUser());
        String session = UUID.randomUUID().toString();
        String id = begin(owner, session, "开始", null).context().runId();
        ChatRunPersistenceService runs = bean(ChatRunPersistenceService.class);
        RunExecutionStore store = bean(RunExecutionStore.class);
        store.startWorkflowAndRecordRunningNode(owner, session, id, WorkflowSnapshot.start("demo", 1, "a", Map.of()));
        String other = UUID.randomUUID().toString();
        assertFalse(runs.bindWorkflowInstance(owner.userId(), session, id, other));
        assertFalse(runs.bindWorkflowInstance(createUser(), session, id, other));
        assertFalse(runs.bindWorkflowInstance(owner.userId(), "other", id, other));
        store.abortRunWithoutCheckpoint(new RunMessageCursor(owner, id, 1, 1), ConversationRunStatus.FAILED, "模拟失败", null);
    }

    @Test void interruptsRunningAndPreservesAtomicallyPausedWaiting() {
        AccountIdentity owner = new AccountIdentity(createUser());
        String runningSession = UUID.randomUUID().toString();
        String valid = UUID.randomUUID().toString();
        RunExecutionStore runStore = bean(RunExecutionStore.class);
        ConversationSessionService sessions = bean(ConversationSessionService.class);
        WorkflowInstancePersistenceService workflows = bean(WorkflowInstancePersistenceService.class);
        waitForQuestion(owner, begin(owner, valid, "保留", null), true);
        AcceptedRun activeRun = begin(owner, runningSession, "运行中", null);
        WorkflowSnapshot running = WorkflowSnapshot.start("demo", 1, "spec", Map.of());
        runStore.startWorkflowAndRecordRunningNode(owner, runningSession, activeRun.context().runId(), running);
        ChatService chat = bean(ChatService.class);
        assertEquals(WorkflowNodeStatus.RUNNING, chat.history(owner, runningSession).orElseThrow()
                .messages().get(1).parts().get(0).node().status());
        sessions.interruptLeftoverRunsOnStartup();
        assertEquals(WorkflowNodeStatus.INTERRUPTED, chat.history(owner, runningSession).orElseThrow()
                .messages().get(1).parts().get(0).node().status());
        assertEquals(WorkflowNodeStatus.WAITING, chat.history(owner, valid).orElseThrow()
                .messages().get(1).parts().get(0).node().status());
        assertEquals("INTERRUPTED", workflows.findById(owner.userId(), running.instanceId()).getWorkflowStatus());
        assertTrue(workflows.findWaiting(owner.userId(), valid).isPresent());
        assertNotNull(begin(owner, valid, "答复", new QuestionReply("q", null)).restoredChatState().getActiveWorkflow());
    }

    private void waitForQuestion(AccountIdentity owner, AcceptedRun accepted, boolean workflow) {
        String id = accepted.context().runId();
        AgentLoopState state = accepted.restoredChatState();
        PendingQuestion question = new PendingQuestion("q", "请确认口径", List.of());
        RunExecutionStore store = bean(RunExecutionStore.class);
        RunMessageCursor cursor = new RunMessageCursor(owner, id, 2, 1);
        AssistantMessage visible = new AssistantMessage(question.questionText());
        if (workflow) {
            WorkflowSnapshot current = state == null ? null : state.getActiveWorkflow();
            if (current == null) {
                current = WorkflowSnapshot.start("demo", 1, "review", Map.of());
                store.startWorkflowAndRecordRunningNode(owner, accepted.context().sessionId(), id, current);
            }
            WorkflowSnapshot waiting = current.withHumanQuestion(question, current.variables());
            if (state == null) {
                AssistantMessage call = toolCall("w", "startWorkFlow", "{\"workflow\":\"demo\",\"request\":\"核对\"}");
                state = new AgentLoopState(List.of(call));
                state.setPendingToolBatch(PendingToolBatch.awaitingToolResult(List.of(), new ToolBatchOrigin(id, 1)));
            }
            state.setActiveWorkflow(waiting);
            store.pauseWorkflowAndCompleteRunWithCheckpoint(cursor, state, visible, new WorkflowPauseCommit(current, waiting));
        } else {
            AssistantMessage call = toolCall("q", "ask_user", "{}");
            state = new AgentLoopState(List.of(call));
            state.setPendingToolBatch(PendingToolBatch.awaitingUserAnswer(question, List.of(), new ToolBatchOrigin(id, 1)));
            store.completeRunWithCheckpoint(cursor, state, visible);
        }
    }

    private static ConfigurableApplicationContext context;
    private static OdsGiteaFixture modelingGit;
    private static String jdbcUrl, dbUser, dbPassword, schema;
    private static JdbcTemplate jdbc;

    @BeforeAll static void startIsolatedSchema() throws Exception {
        jdbcUrl = requiredEnvironment("NAMING_TEST_JDBC_URL");
        dbUser = requiredEnvironment("NAMING_TEST_DB_USER");
        dbPassword = requiredEnvironment("NAMING_TEST_DB_PASSWORD");
        schema = "naming_test_" + UUID.randomUUID().toString().replace("-", "");
        try (Connection connection = DriverManager.getConnection(jdbcUrl, dbUser, dbPassword);
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA " + schema);
        }
        if (Boolean.getBoolean("ods.starrocks.tests")) {
            odsWarehouse = new StarRocksFixture();
            odsWarehouse.start();
            odsWarehouse.seedOrderModel();
        }
        byte[] testKey = new byte[32];
        new java.security.SecureRandom().nextBytes(testKey);
        String passwordHash = new BCryptPasswordEncoder(4).encode("naming-test-only");
        modelingGit = new OdsGiteaFixture(null);
        context = SpringApplication.run(AgentApplication.class,
                "--spring.config.location=classpath:/naming-test.properties",
                "--app.chat.gitea.api-url=" + modelingGit.apiUrl(),
                "--app.account.token-encryption-key=" + java.util.Base64.getEncoder().encodeToString(testKey),
                "--spring.datasource.url=" + jdbcUrl,
                "--spring.datasource.username=" + dbUser,
                "--spring.datasource.password=" + dbPassword,
                "--spring.datasource.hikari.schema=" + schema,
                "--spring.flyway.schemas=" + schema,
                "--spring.flyway.default-schema=" + schema,
                "--spring.flyway.placeholders.bootstrapAdminPasswordHash=" + passwordHash);
        jdbc = new JdbcTemplate(context.getBean(DataSource.class));
    }

    @AfterAll static void closeIsolatedSchema() throws Exception {
        if (context != null) context.close();
        if (modelingGit != null) modelingGit.close();
        if (odsWarehouse != null) odsWarehouse.close();
        if (schema != null) {
            try (Connection connection = DriverManager.getConnection(jdbcUrl, dbUser, dbPassword);
                 Statement statement = connection.createStatement()) {
                statement.execute("DROP SCHEMA " + schema + " CASCADE");
            }
        }
    }

    @Test void oldColumnsAndSoftDeleteRemainUsable() {
        UUID userId = createUser();
        String sessionId = UUID.randomUUID().toString();
        String runId = UUID.randomUUID().toString();
        bean(ChatSessionPersistenceService.class).createIfAbsent(userId, sessionId, "test");
        bean(ChatRunPersistenceService.class).create(userId, runId, sessionId);
        PendingQuestion question = new PendingQuestion("call-2", "选哪个分支？", List.of("main", "dev"));
        AssistantMessage message = AssistantMessage.builder().toolCalls(List.of(
                new AssistantMessage.ToolCall("call-2", "function", "ask_user", "{}"))).build();
        PendingToolBatch pending = PendingToolBatch.awaitingUserAnswer(question, List.of(), new ToolBatchOrigin("run-origin", 3));
        AgentLoopState state = new AgentLoopState(List.of(message));
        state.setPendingToolBatch(pending);
        bean(ChatCheckpointPersistenceService.class).put(userId, sessionId, runId, state);

        WorkflowSnapshot snapshot = WorkflowSnapshot.start("test-workflow", 1, "plan", Map.of("spec", "model"));
        bean(WorkflowInstancePersistenceService.class).start(new AccountIdentity(userId), sessionId, runId, snapshot);
        WorkflowInstanceEntity workflow = bean(WorkflowInstancePersistenceService.class).findById(userId, snapshot.instanceId());
        assertEquals("test-workflow", workflow.getWorkflowName());
        assertEquals("RUNNING", workflow.getWorkflowStatus());
        assertTrue(workflow.getWorkflowSnapshotJson().contains("plan"));

        bean(HistoryMessagePersistenceService.class).append(userId, sessionId, runId, new UserMessage("hello"));
        assertEquals("hello", bean(HistoryMessagePersistenceService.class).eventsByRun(userId, sessionId).get(runId).get(0).message().getText());

        assertTrue(bean(ChatRunPersistenceService.class).finish(userId, runId, ConversationRunStatus.COMPLETED, null));
        AgentLoopState restored = latestState(new AccountIdentity(userId), sessionId);
        assertEquals(3, restored.getPendingToolBatch().origin().assistantMessageSequence());
        assertNull(jdbc.queryForObject("SELECT workflow_instance_id FROM chat_checkpoint WHERE run_id=?", String.class, runId));
        assertTrue(jdbc.queryForObject("SELECT pending_tool_batch::text FROM chat_checkpoint WHERE run_id=?", String.class, runId)
                .contains("originAssistantSequence"));

        // 同一会话原位 Upsert 清除 pending_tool_batch 后，仅保留单行快照且 pending_tool_batch 与 workflow_instance_id 变为 NULL。
        String secondRunId = UUID.randomUUID().toString();
        bean(ChatRunPersistenceService.class).create(userId, secondRunId, sessionId);
        AgentLoopState clearedState = new AgentLoopState(List.of(new AssistantMessage("已收敛")));
        bean(ChatCheckpointPersistenceService.class).put(userId, sessionId, secondRunId, clearedState);
        assertTrue(bean(ChatRunPersistenceService.class).finish(userId, secondRunId, ConversationRunStatus.COMPLETED, null));
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM chat_checkpoint WHERE user_id=? AND session_id=? AND NOT is_deleted",
                Integer.class, userId, sessionId));
        assertNull(jdbc.queryForObject("SELECT pending_tool_batch::text FROM chat_checkpoint WHERE user_id=? AND session_id=? AND NOT is_deleted",
                String.class, userId, sessionId));
        assertNull(jdbc.queryForObject("SELECT workflow_instance_id FROM chat_checkpoint WHERE user_id=? AND session_id=? AND NOT is_deleted",
                String.class, userId, sessionId));
        AgentLoopState afterUpsert = latestState(new AccountIdentity(userId), sessionId);
        assertNull(afterUpsert.getPendingToolBatch());
        assertEquals("已收敛", afterUpsert.messages().get(0).getText());

        GitChangeSet draft = new GitChangeSet();
        draft.setChangeSetId(UUID.randomUUID().toString());
        draft.setSessionId(sessionId);
        draft.setRepositoryName("owner/repo");
        draft.setBranchName("main");
        draft.setBaseCommitSha("base-commit");
        draft.getFileChangesByPath().put("model.sql", new GitFileChange(null, null, "select 1"));
        bean(GitChangeSetRepository.class).save(userId, draft);
        assertEquals("select 1", bean(GitChangeSetRepository.class).find(userId, sessionId).orElseThrow()
                .getFileChangesByPath().get("model.sql").currentContent());
        assertEquals("owner/repo", jdbc.queryForObject("SELECT repository FROM git_change_set WHERE session_id=?", String.class, sessionId));

        bean(ChatSessionPersistenceService.class).delete(userId, sessionId);
        assertNull(bean(ChatSessionPersistenceService.class).find(userId, sessionId));
        assertDeleted("chat_session", "session_id", sessionId);
        assertDeleted("chat_checkpoint", "session_id", sessionId);
        UUID deletedUser = createUser();
        bean(UserAccountPersistenceService.class).deleteById(deletedUser);
        assertNull(bean(UserAccountPersistenceService.class).findById(deletedUser));
        assertDeleted("user_account", "user_id", deletedUser);
        UUID configuredUser = createUserWithoutConfig();
        UserRepositoryConfigEntity configuration = new UserRepositoryConfigEntity();
        configuration.setUserId(configuredUser);
        configuration.setMetricStoreRepository("owner/repo");
        bean(UserRepositoryConfigPersistenceService.class).save(configuration);
        bean(UserRepositoryConfigPersistenceService.class).deleteByUserId(configuredUser);
        assertNull(bean(UserRepositoryConfigPersistenceService.class).findByUserId(configuredUser));
        assertDeleted("user_repository_config", "user_id", configuredUser);
    }

    @Test void failedReplyRetriesOnlyCallsAfterAskWithTheSavedAnswer() {
        UUID userId = createUser();
        AccountIdentity identity = new AccountIdentity(userId);
        String sessionId = UUID.randomUUID().toString();
        RunExecutionStore runStore = bean(RunExecutionStore.class);
        ConversationHistoryQueryService historyQuery = bean(ConversationHistoryQueryService.class);
        AcceptedRun firstRun = begin(identity, sessionId, "start", null);
        ToolCallPart search = ToolCallPart.of(new AssistantMessage.ToolCall("search", "function", "search", "{}"));
        ToolCallPart ask = ToolCallPart.of(new AssistantMessage.ToolCall("ask", "function", "ask_user", "{}"));
        AssistantMessage batch = AssistantMessage.builder().parts(List.of(
                search, TextPart.of("请确认"), ask,
                ToolCallPart.of(new AssistantMessage.ToolCall("tail", "function", "memory_search", "{\"tags\":[\"金额\"]}")),
                TextPart.of("后续说明"),
                ToolCallPart.of(new AssistantMessage.ToolCall("tail2", "function", "memory_search", "{\"tags\":[\"单位\"]}"))))
                .properties(Map.of("source", "test")).build();
        ToolResultPart completedError = new ToolResultPart("search", "search", List.of(TextPart.of("original error")), true, null, Map.of());
        PendingQuestion question = new PendingQuestion("ask", "Continue?", List.of());
        PendingToolBatch pending = PendingToolBatch.awaitingUserAnswer(question, List.of(completedError),
                new ToolBatchOrigin(firstRun.context().runId(), 1));
        AgentLoopState state = new AgentLoopState(List.of(batch, new SystemMessage("hook note")));
        state.setPendingToolBatch(pending);
        runStore.completeRunWithCheckpoint(new RunMessageCursor(identity, firstRun.context().runId(), 1, 1), state, batch);

        AtomicInteger attempts = new AtomicInteger();
        ChatRuntime runtime = memoryRuntime(runStore, (owner, current, tools, attributes, prompt, next) -> {
            if (attempts.incrementAndGet() == 1) throw new IllegalStateException("工具执行后模型调用失败");
            return Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("完成")))));
        });
        List<AgentEvent> events = new ArrayList<>();
        QuestionReply reply = new QuestionReply("ask", null);
        runtime.run(begin(identity, sessionId, "yes", reply), "yes", events::add);
        assertEquals(AgentEventType.ERROR, events.get(events.size() - 1).getEventType());
        AgentLoopState saved = latestState(identity, sessionId);
        assertEquals(question, saved.pendingQuestion());
        assertEquals(batch.getParts(), saved.lastAssistant().getParts());
        assertEquals("test", saved.lastAssistant().getMetadata().get("source"));
        ConversationHistoryView view = historyQuery.findConversationHistoryView(identity, sessionId).orElseThrow();
        assertEquals(question, view.getPendingQuestion());
        assertThrows(StaleQuestionReplyException.class, () -> begin(identity, sessionId, "no", null));

        runtime.run(begin(identity, sessionId, "yes", reply), "yes", events::add);
        assertEquals(AgentEventType.COMPLETED, events.get(events.size() - 1).getEventType());
        AgentLoopState completed = latestState(identity, sessionId);
        assertNull(completed.getPendingToolBatch());
        assertEquals("hook note", completed.messages().get(2).getText());
        ToolResponseMessage receipts = (ToolResponseMessage) completed.messages().get(1);
        assertEquals(List.of("search", "ask", "tail", "tail2"), receipts.getResults().stream().map(ToolResultPart::id).toList());
        assertTrue(receipts.getResults().get(0).isError());
        assertEquals("original error", receipts.getResults().get(0).toToolResponse().responseData());
        assertEquals("yes", receipts.getResults().get(1).toToolResponse().responseData());
        assertEquals("true", receipts.getResults().get(2).attributes().get("runtime.toolSkipped"));
        assertEquals("true", receipts.getResults().get(3).attributes().get("runtime.toolSkipped"));
    }

    @Test void staleWorkflowCannotOverwriteAdvancedNode() {
        AccountIdentity owner = new AccountIdentity(createUser());
        String session = UUID.randomUUID().toString();
        RunExecutionStore store = bean(RunExecutionStore.class);
        String runId = begin(owner, session, "开始", null).context().runId();
        WorkflowSnapshot current = WorkflowSnapshot.start("test-workflow", 1, "plan", Map.of());
        store.startWorkflowAndRecordRunningNode(owner, session, runId, current);

        assertEquals(0L, current.instanceVersion());
        WorkflowSnapshot saved = store.advanceWorkflowAndRecordNodeEvents(owner, runId, current, current.nextNode("review", Map.of()),
                current.progress(WorkflowNodeStatus.COMPLETED, null));
        assertEquals(1L, saved.instanceVersion());
        assertThrows(IllegalStateException.class,
                () -> store.advanceWorkflowAndRecordNodeEvents(owner, runId, current, current.nextNode("draft", Map.of()),
                        current.progress(WorkflowNodeStatus.COMPLETED, null)));

        WorkflowInstanceEntity row = bean(WorkflowInstancePersistenceService.class).findById(owner.userId(), current.instanceId());
        assertEquals(1L, row.getInstanceVersion().longValue());
        assertEquals("review", JSON.parseObject(row.getWorkflowSnapshotJson()).getString("node"));
    }

    @Test void pausedWorkflowToolResumesAcrossTwoClaimsAndCompletedWorkflowSurvivesMainFailure() {
        UUID userId = createUser();
        AccountIdentity identity = new AccountIdentity(userId);
        String sessionId = UUID.randomUUID().toString();
        RunExecutionStore runStore = bean(RunExecutionStore.class);
        ConversationHistoryQueryService historyQuery = bean(ConversationHistoryQueryService.class);
        AcceptedRun firstRun = begin(identity, sessionId, "start", null);
        WorkflowSnapshot binding = WorkflowSnapshot.start("test-workflow", 1, "plan", Map.of());
        runStore.startWorkflowAndRecordRunningNode(identity, sessionId, firstRun.context().runId(), binding);
        PendingQuestion firstQuestion = new PendingQuestion("first", "First?", List.of());
        WorkflowSnapshot firstWaiting = binding.withHumanQuestion(firstQuestion, binding.variables());
        AssistantMessage parentBatch = AssistantMessage.builder().toolCalls(List.of(
                new AssistantMessage.ToolCall("call-wf", "function", "startWorkFlow", "{\"workflow\":\"test-workflow\",\"request\":\"start\"}"),
                new AssistantMessage.ToolCall("tail", "function", "search", "{}"))).build();
        AgentLoopState firstChat = new AgentLoopState(List.of(new UserMessage("start"), parentBatch));
        firstChat.setPendingToolBatch(PendingToolBatch.awaitingToolResult(List.of(),
                new ToolBatchOrigin(firstRun.context().runId(), 1)));
        firstChat.setActiveWorkflow(firstWaiting);
        runStore.pauseWorkflowAndCompleteRunWithCheckpoint(new RunMessageCursor(identity, firstRun.context().runId(), 2, 1),
                firstChat, new AssistantMessage("First?"), new WorkflowPauseCommit(binding, firstWaiting));
        assertEquals(binding.instanceId(), jdbc.queryForObject(
                "SELECT workflow_instance_id FROM chat_checkpoint WHERE user_id=? AND session_id=? AND NOT is_deleted",
                String.class, userId, sessionId));

        ConversationHistoryView snap = historyQuery.findConversationHistoryView(identity, sessionId).orElseThrow();
        assertEquals(firstQuestion, snap.getPendingQuestion());
        assertEquals("call-wf", snap.getPendingToolCallId());
        assertEquals(firstRun.context().runId(), snap.getPendingToolOriginRunId());

        assertThrows(StaleQuestionReplyException.class, () -> begin(identity, sessionId, "one", null));
        AcceptedRun secondRun = begin(identity, sessionId, "one", new QuestionReply("first", null));
        WorkflowSnapshot second = secondRun.restoredChatState().getActiveWorkflow();
        assertEquals(binding.instanceId(), second.instanceId());
        assertEquals(2L, second.instanceVersion());
        PendingQuestion secondQuestion = new PendingQuestion("second", "Second?", List.of());
        WorkflowSnapshot secondWaiting = second.withHumanQuestion(secondQuestion, second.variables());
        AgentLoopState secondChat = secondRun.restoredChatState();
        runStore.pauseWorkflowAndCompleteRunWithCheckpoint(new RunMessageCursor(identity, secondRun.context().runId(), 2, 1),
                secondChat, new AssistantMessage("Second?"), new WorkflowPauseCommit(second, secondWaiting));

        assertNull(latestState(identity, sessionId).pendingQuestion());
        assertEquals(secondQuestion, historyQuery.findConversationHistoryView(identity, sessionId).orElseThrow().getPendingQuestion());
        assertThrows(StaleQuestionReplyException.class, () -> begin(identity, sessionId, "one", new QuestionReply("first", null)));
        AcceptedRun thirdRun = begin(identity, sessionId, "two", new QuestionReply("second", null));
        assertEquals(parentBatch.getToolCalls(), thirdRun.restoredChatState().lastAssistant().getToolCalls());
        WorkflowSnapshot third = thirdRun.restoredChatState().getActiveWorkflow();
        assertEquals(binding.instanceId(), third.instanceId());
        assertEquals(4L, third.instanceVersion());
        runStore.completeWorkflowAndRecordNodeEvent(identity, thirdRun.context().runId(), third,
                third.nextNode(com.dataagent.runtime.workflow.WorkflowGraph.END, Map.of("result", "ok")),
                third.progress(WorkflowNodeStatus.COMPLETED, null));
        runStore.abortRunWithoutCheckpoint(new RunMessageCursor(identity, thirdRun.context().runId(), 2, 1),
                ConversationRunStatus.FAILED, "summary failed", null);

        WorkflowInstanceEntity completedRow = bean(WorkflowInstancePersistenceService.class).findById(userId, binding.instanceId());
        assertEquals("COMPLETED", completedRow.getWorkflowStatus());

        assertThrows(StaleQuestionReplyException.class, () -> begin(identity, sessionId, "two", new QuestionReply("second", null)));
        AgentLoopState restored = begin(identity, sessionId, "新问题", null).restoredChatState();
        assertNull(restored.getPendingToolBatch());
        assertNull(restored.getActiveWorkflow());
        assertEquals(List.of(parentBatch.getToolCalls().get(0)), restored.lastAssistant().getToolCalls());
        ToolResponseMessage response = (ToolResponseMessage) restored.messages().get(2);
        assertEquals(List.of("call-wf"), response.getResults().stream().map(ToolResultPart::id).toList());
        assertEquals("工作流暂停点已失效，无法恢复", response.getResults().get(0).toToolResponse().responseData());
    }

    @Test void renamedServicesWireWithoutDuplicateBeans() {
        assertEquals(1, context.getBeansOfType(RunExecutionStore.class).size());
        assertEquals(1, context.getBeansOfType(GitChangeSetRepository.class).size());
        assertNotNull(bean(com.dataagent.tool.git.GitChangeSetService.class));
        assertSame(bean(GitChangeSetPersistenceService.class), context.getBean("gitChangeSetPersistenceService"));
    }

    @Test void memorySearchIsOwnedAndDistinct() {
        UUID a = createUser();
        UUID b = createUser();
        UserMemoryPersistenceService memory = bean(UserMemoryPersistenceService.class);
        MemoryItem x = new MemoryItem(new UUID(0, 1), "单位是万元", List.of("金额", "展示偏好"));
        MemoryItem y = new MemoryItem(new UUID(0, 2), "使用折线图", List.of("展示偏好"));
        MemoryItem other = new MemoryItem(UUID.randomUUID(), "私有", List.of("金额", "仅 B"));
        memory.insert(b, other);
        memory.insert(a, y);
        memory.insert(a, x);
        assertEquals(List.of(x, y), memory.search(a, x.tags()));
        assertTrue(memory.find(b, x.id()).isEmpty());
        assertTrue(memory.search(a, List.of("未知")).isEmpty());
        assertEquals(2, memory.listTags(a).size());
        assertFalse(memory.listTags(a).contains("仅 B"));
        assertEquals(List.of(other), memory.search(b, List.of("金额")));
        jdbc.update("UPDATE user_memory SET content=content WHERE user_id=?", a);
        assertEquals(List.of(x, y), memory.search(a, List.of("展示偏好")));
    }

    @Test void memoryChangesRequireOriginalVersion() {
        UUID a = createUser();
        UUID b = createUser();
        UserMemoryPersistenceService memory = bean(UserMemoryPersistenceService.class);
        MemoryItem x = new MemoryItem(UUID.randomUUID(), "万元", List.of("金额"));
        MemoryItem y = new MemoryItem(UUID.randomUUID(), "折线图", List.of("图表"));
        MemoryItem edited = new MemoryItem(x.id(), x.content(), List.of("单位"));
        memory.insert(a, x);
        memory.insert(a, y);
        memory.insert(b, new MemoryItem(UUID.randomUUID(), "亿元", x.tags()));
        assertFalse(memory.softDelete(b, x.id(), 1));
        assertFalse(memory.replace(b, edited, 1));
        assertTrue(memory.replace(a, edited, 1));
        assertFalse(memory.listTags(a).contains("金额"));
        assertTrue(memory.replace(a, x, 2));
        assertEquals(3L, memory.find(a, x.id()).orElseThrow().version());
        assertFalse(memory.replace(a, edited, 1));
        assertFalse(memory.softDelete(a, x.id(), 1));
        assertTrue(memory.softDelete(a, x.id(), 3));
        assertTrue(memory.find(a, x.id()).isEmpty());
        assertFalse(memory.replace(a, edited, 3));
        assertFalse(memory.listTags(a).contains("金额"));
        bean(UserAccountPersistenceService.class).deleteById(a);
        assertDeleted("user_memory", "id", y.id());
        assertEquals(x.tags(), memory.listTags(b));
    }

    private Map<String, Object> memoryContext(UUID userId) {
        return Map.of(AccountToolContext.TOOL_CONTEXT_KEY, new AccountToolContext(userId, null, null, 1L, null));
    }

    @Test void memoryToolsUseTheAccountOfEachInvocation() {
        UUID owner = createUser();
        UUID other = createUser();
        UserMemoryPersistenceService memory = bean(UserMemoryPersistenceService.class);
        ToolContext invocation = new ToolContext(memoryContext(owner));
        MemoryUpsertTool upsert = bean(MemoryUpsertTool.class);
        MemoryDeleteTool delete = bean(MemoryDeleteTool.class);
        MemoryWriteResponse created = upsert.execute(new MemoryUpsertArguments(null, "万元", List.of("金额")), invocation);
        assertEquals("created", created.status());
        UUID id = created.id();
        MemorySnapshot original = new MemorySnapshot(new MemoryItem(id, "万元", List.of("金额")), 1);
        assertEquals(original, memory.find(owner, id).orElseThrow());

        MemoryUpsertArguments edit = new MemoryUpsertArguments(id, "亿元", List.of("单位"));
        MemoryDeleteArguments removal = new MemoryDeleteArguments(id);
        ToolContext otherInvocation = new ToolContext(memoryContext(other));
        assertEquals("记忆不存在", assertThrows(IllegalArgumentException.class,
                () -> upsert.execute(edit, otherInvocation)).getMessage());
        assertEquals("记忆不存在", assertThrows(IllegalArgumentException.class,
                () -> delete.execute(removal, otherInvocation)).getMessage());
        assertEquals(original, memory.find(owner, id).orElseThrow());
        assertTrue(memory.listTags(other).isEmpty());

        assertEquals(new MemoryWriteResponse("updated", id), upsert.execute(edit, invocation));
        assertEquals(new MemorySnapshot(new MemoryItem(id, "亿元", List.of("单位")), 2), memory.find(owner, id).orElseThrow());
        assertEquals(new MemoryWriteResponse("deleted", id), delete.execute(removal, invocation));
        assertTrue(memory.find(owner, id).isEmpty());
        assertDeleted("user_memory", "id", id);
    }

    private MemoryWriteResponse response(ToolResultPart receipt) {
        return JsonMapper.builder().build().readValue(receipt.toToolResponse().responseData(), MemoryWriteResponse.class);
    }

    private AssistantMessage askToSaveMemory(String callId) {
        return AssistantMessage.builder().toolCalls(List.of(new AssistantMessage.ToolCall(
                callId, "function", "ask_user", """
                {"question":"将金额单位保存为万元？","options":["确认新增","取消"]}
                """))).build();
    }

    @Test void modelAsksSeparatelyAndNewTagsAreVisibleOnNextCallAndAcrossSessions() {
        AccountIdentity owner = new AccountIdentity(createUser());
        String session = UUID.randomUUID().toString();
        RunExecutionStore store = bean(RunExecutionStore.class);
        UserMemoryPersistenceService memory = bean(UserMemoryPersistenceService.class);
        JsonMapper json = JsonMapper.builder().build();
        List<List<String>> catalogs = new ArrayList<>();
        AssistantMessage create = AssistantMessage.builder().toolCalls(List.of(new AssistantMessage.ToolCall(
                "m", "function", "memory_upsert", "{\"content\":\"万元\",\"tags\":[\"金额\"]}"))).build();
        AssistantMessage search = AssistantMessage.builder().toolCalls(List.of(new AssistantMessage.ToolCall(
                "s", "function", "memory_search", "{\"tags\":[\"金额\"]}"))).build();
        Queue<AssistantMessage> script = new ArrayDeque<>(List.of(askToSaveMemory("ask1"), new AssistantMessage("已取消"),
                askToSaveMemory("ask2"), create, new AssistantMessage("已保存"), search, new AssistantMessage("万元")));
        ModelInterceptor capture = (identity, state, tools, attributes, prompt, next) -> {
            ToolCallingChatOptions options = (ToolCallingChatOptions) prompt.getOptions();
            String schema = options.getToolCallbacks().stream().map(tool -> tool.getToolDefinition())
                    .filter(tool -> "memory_search".equals(tool.name())).findFirst().orElseThrow().inputSchema();
            JsonNode tags = json.readTree(schema).at("/properties/tags/items/enum");
            catalogs.add(tags.isMissingNode() ? List.of() : List.of(json.treeToValue(tags, String[].class)));
            assertFalse(schema.contains("万元"));
            return Flux.just(new ChatResponse(List.of(new Generation(script.remove()))));
        };
        ChatRuntime runtime = memoryRuntime(store, capture);
        runMemoryChat(runtime, owner, session, "记住我的金额单位", null);
        assertEquals("ask1", latestState(owner, session).pendingQuestion().toolCallId());
        assertTrue(memory.listTags(owner.userId()).isEmpty());
        QuestionReply firstReply = new QuestionReply("ask1", null);
        runMemoryChat(runtime, owner, session, "取消", firstReply);
        assertNull(latestState(owner, session).pendingQuestion());
        assertTrue(memory.listTags(owner.userId()).isEmpty());

        runMemoryChat(runtime, owner, session, "重新申请", null);
        PendingToolBatch second = latestState(owner, session).getPendingToolBatch();
        assertEquals("ask2", second.pendingQuestion().toolCallId());
        assertTrue(memory.listTags(owner.userId()).isEmpty());
        assertThrows(StaleQuestionReplyException.class, () -> begin(owner, session, "确认新增", firstReply));
        runMemoryChat(runtime, owner, session, "确认新增", new QuestionReply("ask2", null));
        AgentLoopState saved = latestState(owner, session);
        assertNull(saved.pendingQuestion());
        List<ToolResultPart> results = saved.messages().stream().filter(ToolResponseMessage.class::isInstance)
                .map(ToolResponseMessage.class::cast).flatMap(message -> message.getResults().stream())
                .toList();
        assertEquals(List.of("ask_user", "ask_user", "memory_upsert"), results.stream().map(ToolResultPart::name).toList());
        assertEquals("取消", results.get(0).toToolResponse().responseData());
        assertEquals("确认新增", results.get(1).toToolResponse().responseData());
        MemoryWriteResponse created = response(results.get(2));
        assertEquals("created", created.status());
        assertEquals(List.of(List.of(), List.of(), List.of(), List.of(), List.of("金额")), catalogs);

        catalogs.clear();
        String other = UUID.randomUUID().toString();
        runMemoryChat(runtime, owner, other, "金额单位", null);
        assertEquals(List.of(List.of("金额"), List.of("金额")), catalogs);
        ToolResponseMessage receipt = latestState(owner, other).messages().stream()
                .filter(ToolResponseMessage.class::isInstance).map(ToolResponseMessage.class::cast).findFirst().orElseThrow();
        String text = receipt.getResults().get(0).toToolResponse().responseData();
        List<MemoryItem> hits = json.readValue(text, MemorySearchResponse.class).items();
        assertEquals(1, hits.size());
        assertEquals(created.id(), hits.get(0).id());
        assertEquals("万元", hits.get(0).content());
        assertTrue(script.isEmpty());
    }

    @Test void recentConversationsExposeOnlyTheirLockedBranch() {
        AccountIdentity owner = new AccountIdentity(createUser());
        String session = UUID.randomUUID().toString();
        ChatSessionPersistenceService sessions = bean(ChatSessionPersistenceService.class);
        sessions.createIfAbsent(owner.userId(), session, "订单");
        ChatService service = bean(ChatService.class);
        JsonMapper json = JsonMapper.builder().build();
        assertFalse(json.valueToTree(service.recent(owner)).get(0).has("gitBranch"));

        GitRepositoryBranch locked = new GitRepositoryBranch("org/repo", "feat/orders");
        sessions.bindGit(owner.userId(), session, locked);
        JsonNode summary = json.valueToTree(service.recent(owner)).get(0);
        assertEquals(session, summary.get("sessionId").asString());
        assertEquals("org/repo", summary.get("gitBranch").get("repositoryName").asString());
        assertEquals("feat/orders", summary.get("gitBranch").get("branchName").asString());
        assertEquals(locked, service.history(owner, session).orElseThrow().gitBranch());
    }

    @Test void pickerUsesBoundRepositoryAndPassesCreatedBranchToChat() {
        AccountService accounts = bean(AccountService.class);
        UUID user = accounts.register("test-" + UUID.randomUUID(), "local-test").userId();
        accounts.saveConfiguration(user, "org/repo", "picker-token", accounts.configuration(user).configVersion());
        assertEquals(List.of("main", "dbt-dev"), accounts.branches(user, 1).data().branches());
        GitRepositoryBranch created = accounts.createBranch(user, new GitCreateBranchRequest("org/repo", "dbt-dev", "feat/orders"));
        assertEquals(new GitRepositoryBranch("org/repo", "feat/orders"), created);
        assertEquals("BRANCH_EXISTS", assertThrows(GitRepositoryException.class, () ->
                accounts.createBranch(user, new GitCreateBranchRequest("org/repo", "dbt-dev", "main"))).code());
        assertEquals("REPOSITORY_MISMATCH", assertThrows(GitRepositoryException.class, () ->
                accounts.createBranch(user, new GitCreateBranchRequest("other/repo", "dbt-dev", "feat/orders"))).code());
        RunExecutionStore store = bean(RunExecutionStore.class);
        List<Object> selections = new ArrayList<>();
        ChatRuntime runtime = memoryRuntime(store, (identity, state, tools, attributes, prompt, next) -> {
            ToolCallingChatOptions options = (ToolCallingChatOptions) prompt.getOptions();
            selections.add(options.getToolContext().get(GitToolContext.SELECTION));
            return Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("完成")))));
        });
        ChatService service = new ChatService(bean(ChatProperties.class),
                bean(ConversationSessionService.class), bean(ConversationHistoryQueryService.class), runtime);
        ChatRequest request = new ChatRequest(UUID.randomUUID().toString(), "开始");
        request.setGitBranch(created);
        service.stream(new AccountIdentity(user), request).collectList().block(Duration.ofSeconds(10));
        assertEquals(created, service.history(new AccountIdentity(user), request.getSessionId()).orElseThrow().gitBranch());
        service.stream(new AccountIdentity(user), new ChatRequest(request.getSessionId(), "继续")).collectList().block(Duration.ofSeconds(10));
        assertEquals(List.of(created, created), selections);
        request.setGitBranch(new GitRepositoryBranch("org/repo", "main"));
        assertEquals("GIT_BRANCH_CONFLICT", assertThrows(AccountException.class, () ->
                service.stream(new AccountIdentity(user), request)).code());
        request.setGitBranch(new GitRepositoryBranch("other/repo", "feat/orders"));
        assertEquals("REPOSITORY_MISMATCH", assertThrows(AccountException.class, () ->
                service.stream(new AccountIdentity(user), request)).code());
        assertEquals(created, service.history(new AccountIdentity(user), request.getSessionId()).orElseThrow().gitBranch());

        String defaultSession = UUID.randomUUID().toString();
        service.stream(new AccountIdentity(user), new ChatRequest(defaultSession, "默认分支")).collectList().block(Duration.ofSeconds(10));
        assertEquals(new GitRepositoryBranch("org/repo", "main"),
                service.history(new AccountIdentity(user), defaultSession).orElseThrow().gitBranch());
        ChatRequest switchRequest = new ChatRequest(defaultSession, "切换");
        switchRequest.setGitBranch(created);
        assertEquals("GIT_BRANCH_CONFLICT", assertThrows(AccountException.class, () ->
                service.stream(new AccountIdentity(user), switchRequest)).code());
    }

    @Test void runContextUsesSessionBindingsAndCurrentAccountCredentials() {
        AccountIdentity owner = new AccountIdentity(createUser());
        AccountService accounts = bean(AccountService.class);
        accounts.saveConfiguration(owner.userId(), "org/repo", "first-token", accounts.configuration(owner.userId()).configVersion());
        ConversationSessionService sessions = bean(ConversationSessionService.class);
        RunExecutionStore runStore = bean(RunExecutionStore.class);
        String session = UUID.randomUUID().toString();
        OdsSelection selection = new OdsSelection(odsRow(owner.userId(), "订单").getId(), 1);
        GitRepositoryBranch branch = new GitRepositoryBranch("org/repo", "dbt-dev");

        AcceptedRun first = sessions.acceptChatTurn(owner, new ChatRequest(session, "开始", null, selection, branch));
        Map<String, Object> tools = first.context().toolContext();
        assertEquals(session, tools.get(AgentTool.SESSION_ID));
        assertEquals(first.context().runId(), tools.get(AgentTool.RUN_ID));
        assertEquals(accounts.toolContext(owner.userId()), tools.get(AccountToolContext.TOOL_CONTEXT_KEY));
        assertEquals(branch, tools.get(GitToolContext.SELECTION));
        assertEquals(selection.dataSourceId(), ((OdsBinding) tools.get(OdsBinding.CONTEXT_KEY)).dataSourceId());
        assertThrows(UnsupportedOperationException.class, tools::clear);
        runStore.abortRunWithoutCheckpoint(new RunMessageCursor(owner, first.context().runId(), 1, 1),
                ConversationRunStatus.FAILED, "测试", null);

        accounts.saveConfiguration(owner.userId(), "org/repo", "next-token", accounts.configuration(owner.userId()).configVersion());
        AcceptedRun next = sessions.acceptChatTurn(owner, new ChatRequest(session, "继续"));
        Map<String, Object> resumed = next.context().toolContext();
        assertEquals(branch, resumed.get(GitToolContext.SELECTION));
        assertEquals(tools.get(OdsBinding.CONTEXT_KEY), resumed.get(OdsBinding.CONTEXT_KEY));
        assertEquals("next-token", ((AccountToolContext) resumed.get(AccountToolContext.TOOL_CONTEXT_KEY)).giteaToken());
        assertNotSame(tools.get(GitToolContext.CONTEXT_KEY), resumed.get(GitToolContext.CONTEXT_KEY));
        runStore.abortRunWithoutCheckpoint(new RunMessageCursor(owner, next.context().runId(), 1, 1),
                ConversationRunStatus.FAILED, "测试", null);
    }

    @Test void streamRunsOnlyAfterSuccessfulAdmission() {
        AccountService accounts = bean(AccountService.class);
        AccountIdentity owner = new AccountIdentity(accounts.register("test-" + UUID.randomUUID(), "local-test").userId());
        String session = UUID.randomUUID().toString();
        String other = UUID.randomUUID().toString();
        RunExecutionStore store = bean(RunExecutionStore.class);
        ConversationHistoryQueryService historyQuery = bean(ConversationHistoryQueryService.class);
        ChatRunPersistenceService runs = bean(ChatRunPersistenceService.class);
        AtomicInteger calls = new AtomicInteger();
        ChatRuntime runtime = memoryRuntime(store, (identity, state, tools, attributes, prompt, next) -> {
            assertTrue(runs.hasActive(owner.userId(), session));
            calls.incrementAndGet();
            return Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("完成")))));
        });
        ChatService service = new ChatService(bean(ChatProperties.class),
                bean(ConversationSessionService.class), historyQuery, runtime);

        List<AgentEvent> events = service.stream(owner, new ChatRequest(session, "开始"))
                .collectList().block(Duration.ofSeconds(10));
        assertEquals(AgentEventType.STARTED, events.get(0).getEventType());
        assertEquals(AgentEventType.COMPLETED, events.get(events.size() - 1).getEventType());
        assertFalse(runs.hasActive(owner.userId(), session));
        assertThrows(StaleQuestionReplyException.class, () ->
                service.stream(owner, new ChatRequest(other, "继续", new QuestionReply("old", null))));
        assertTrue(historyQuery.findConversationHistoryView(owner, other).isEmpty());
        assertEquals(1, calls.get());
    }

    private AssistantMessage toolCall(String id, String name, String arguments) {
        return AssistantMessage.builder().toolCalls(List.of(new AssistantMessage.ToolCall(id, "function", name, arguments))).build();
    }

    private WorkflowSnapshot runDbt(ChatRuntime runtime, AccountIdentity owner, String session, String input,
            QuestionReply reply, AtomicInteger edits) {
        ConversationSessionService sessions = bean(ConversationSessionService.class);
        AcceptedRun accepted = sessions.acceptChatTurn(owner, new ChatRequest(session, input, reply));
        WorkflowSnapshot claimed = accepted.restoredChatState() == null ? null : accepted.restoredChatState().getActiveWorkflow();
        runtime.run(accepted, input, event -> {
            if (event.getEventType() == AgentEventType.TOOL_STARTED
                    && Set.of("git_create", "git_edit", "git_delete").contains(event.getToolCall().getToolName())) {
                edits.incrementAndGet();
            }
        });
        return claimed;
    }

    @Test void draftPausesOnConflictingKnowledgeAndKeepsDecisionAcrossRevisions() {
        AccountIdentity owner = new AccountIdentity(createUser());
        String session = UUID.randomUUID().toString();
        WorkflowInstancePersistenceService workflows = bean(WorkflowInstancePersistenceService.class);
        AtomicInteger edits = new AtomicInteger();
        List<Set<String>> toolNames = new ArrayList<>();
        List<String> instructions = new ArrayList<>();
        List<String> receipts = new ArrayList<>();
        AssistantMessage start = toolCall("start", StartWorkflowTool.NAME,
                "{\"workflow\":\"dbt-modeling\",\"request\":\"新增 GMV\"}");
        String decision = "用户已选财务库《财务指标规范》扣除退款";
        Queue<AssistantMessage> script = new ArrayDeque<>(List.of(start, new AssistantMessage("新增 GMV"),
                new AssistantMessage("财务库《财务指标规范》扣除退款"),
                toolCall("search", SearchKnowledgeTool.NAME, "{\"query\":\"GMV\"}"),
                toolCall("metric", AskUserTool.NAME,
                        "{\"question\":\"财务库《财务指标规范》扣除退款，运营库《运营指标规范》包含退款，本次采用哪种？\"}"),
                new AssistantMessage(decision), new AssistantMessage("已返工。" + decision),
                new AssistantMessage("改为包含退款"), new AssistantMessage("按新需求包含退款"),
                new AssistantMessage("使用运营口径包含退款"), start, new AssistantMessage("独立会话需求"),
                new AssistantMessage("独立计划"), new AssistantMessage("独立草稿")));
        ModelInterceptor capture = (identity, state, tools, attributes, prompt, next) -> {
            toolNames.add(Set.copyOf(tools.keySet()));
            instructions.add(prompt.getInstructions().get(1).getText());
            for (Message message : prompt.getInstructions()) {
                if (message instanceof ToolResponseMessage response) {
                    for (ToolResultPart result : response.getResults()) {
                        receipts.add(result.toToolResponse().responseData());
                    }
                }
            }
            return Flux.just(new ChatResponse(List.of(new Generation(script.remove()))));
        };
        SearchKnowledgeTool search = new SearchKnowledgeTool((userId, query, kb, limit) -> List.of(
                new KnowledgeSearchHit("ops", UUID.randomUUID(), "运营库", UUID.randomUUID(), "运营指标规范",
                        "交易额", "GMV 包含退款", 1, List.of())), 5);
        ReactAgent agent = new ReactAgent("chat", "规则",
                new ModelStreamCaller(prompt -> fail("不能请求外部服务"), List.of(capture)),
                bean(AgentHooks.class), bean(ToolExecutor.class), () -> Stream.of(
                        new StartWorkflowTool(Map.of(DbtModelingWorkflow.NAME, "建模")), search, bean(AskUserTool.class),
                        bean(GitCreateTool.class), bean(GitEditTool.class), bean(GitDeleteTool.class),
                        bean(GitCommitTool.class), bean(GitDiscardTool.class),
                        bean(MemoryUpsertTool.class), bean(MemoryDeleteTool.class)));
        RunExecutionStore runStore = bean(RunExecutionStore.class);
        ConversationHistoryQueryService historyQuery = bean(ConversationHistoryQueryService.class);
        ChatRuntime runtime = new ChatRuntime(Optional.of(agent), new WorkflowRunner(runStore,
                List.of(bean(DbtModelingWorkflow.class).build(agent))), runStore);

        runDbt(runtime, owner, session, "新增 GMV", null, edits);
        runDbt(runtime, owner, session, StartWorkflowTool.CONFIRM_REPLY,
                new QuestionReply("start", StartWorkflowTool.ACTION_CONFIRM), edits);
        WorkflowSnapshot waiting = workflows.waiting(owner.userId(), session).orElseThrow();
        assertEquals("draft", waiting.nodeId());
        assertEquals("developer", waiting.pausedAgent().agentName());
        assertEquals("metric", waiting.pendingQuestion().toolCallId());
        assertNull(latestState(owner, session).pendingQuestion());
        assertEquals(waiting.pendingQuestion(), historyQuery.findConversationHistoryView(owner, session).orElseThrow().getPendingQuestion());
        assertEquals(0, edits.get());
        assertEquals(5, instructions.size());
        assertTrue(instructions.get(3).contains("财务指标规范"));
        assertTrue(receipts.stream().anyMatch(result -> result.contains("运营指标规范")));
        assertTrue(toolNames.get(3).containsAll(Set.of("ask_user", "search_knowledge", "git_create", "git_edit", "git_delete")));
        for (String tool : List.of("git_commit", "git_discard", "memory_upsert", "memory_delete")) {
            assertFalse(toolNames.get(3).contains(tool), tool);
        }

        WorkflowSnapshot claimed = runDbt(runtime, owner, session, "扣除退款", new QuestionReply("metric", null), edits);
        assertEquals(waiting.nodeVisitId(), claimed.nodeVisitId());
        assertTrue(receipts.contains("扣除退款"));
        WorkflowSnapshot review = workflows.waiting(owner.userId(), session).orElseThrow();
        assertEquals("review", review.nodeId());
        assertEquals(decision, review.variables().get("draftSummary"));
        runDbt(runtime, owner, session, "修改草稿：补注释", new QuestionReply(review.pendingQuestion().toolCallId(), null), edits);
        assertTrue(instructions.get(6).contains(decision));
        WorkflowSnapshot revised = workflows.waiting(owner.userId(), session).orElseThrow();
        runDbt(runtime, owner, session, "变更需求：改为包含退款",
                new QuestionReply(revised.pendingQuestion().toolCallId(), null), edits);
        assertTrue(instructions.get(7).contains(decision));
        assertTrue(instructions.get(7).contains("改为包含退款"));
        assertTrue(instructions.get(8).contains("改为包含退款"));
        assertTrue(instructions.get(9).contains("按新需求包含退款"));
        for (int node : List.of(1, 2, 3)) {
            assertTrue(instructions.get(node).contains("立即单独调用 ask_user"));
            assertTrue(instructions.get(node).contains("出处"));
        }
        String isolatedSession = UUID.randomUUID().toString();
        runDbt(runtime, owner, isolatedSession, "新增 GMV", null, edits);
        runDbt(runtime, owner, isolatedSession, StartWorkflowTool.CONFIRM_REPLY,
                new QuestionReply("start", StartWorkflowTool.ACTION_CONFIRM), edits);
        assertFalse(instructions.get(11).contains("包含退款"));
        assertFalse(instructions.get(11).contains(decision));
    }

    private ChatRuntime memoryRuntime(RunExecutionStore store, ModelInterceptor capture) {
        ReactAgent agent = new ReactAgent("chat", "规则",
                new ModelStreamCaller(prompt -> fail("不应访问外部模型"), List.of(capture)),
                bean(AgentHooks.class), bean(ToolExecutor.class), () -> Stream.of(
                        bean(MemorySearchTool.class), bean(MemoryUpsertTool.class), bean(MemoryDeleteTool.class), bean(AskUserTool.class)));
        return new ChatRuntime(Optional.of(agent), new WorkflowRunner(store, List.of()), store);
    }

    private void runMemoryChat(ChatRuntime runtime, AccountIdentity owner, String session, String text, QuestionReply reply) {
        AcceptedRun accepted = begin(owner, session, text, reply);
        runtime.run(accepted, text, event -> {});
    }

    private AcceptedRun begin(AccountIdentity owner, String session, String question, QuestionReply reply) {
        return bean(ConversationSessionService.class).acceptChatTurn(owner, new ChatRequest(session, question, reply));
    }

    private AgentLoopState latestState(AccountIdentity owner, String session) {
        ChatCheckpointPersistenceService checkpoints = bean(ChatCheckpointPersistenceService.class);
        return checkpoints.decode(checkpoints.getLatestCompleted(owner.userId(), session).orElseThrow());
    }

    private UUID createKnowledgeBase(UUID user) {
        UUID kb = UUID.randomUUID();
        jdbc.update("insert into knowledge_bases(id,user_id,name) values (?,?,?)", kb, user, kb.toString());
        return kb;
    }

    private KnowledgeSyncTarget createBoundDocument(UUID user, UUID kb, String externalId) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO knowledge_documents(id, user_id, knowledge_base_id, title, content, content_hash,
                    index_status, source_type, external_id, source_url)
                VALUES (?, ?, ?, '标题', '正文', 'hash', 'INDEXED', 'FEISHU', ?, ?)
                """, id, user, kb, externalId, "https://test.feishu.cn/docx/" + externalId);
        return new KnowledgeSyncTarget(user, kb, id);
    }

    private final TestFeishuDocumentClient feishu = new TestFeishuDocumentClient();
    private final RecordingIndexStore index = new RecordingIndexStore();

    private KnowledgeBaseService library() {
        return new KnowledgeBaseService(bean(KnowledgeBasePersistenceService.class),
                bean(KnowledgeDocumentPersistenceService.class), new MarkdownDocumentChunker(800, 150),
                inputs -> List.of(new float[]{1}), index);
    }

    private FeishuSyncTransactions syncTransactions() {
        FeishuSyncTransactions transactions = new FeishuSyncTransactions(bean(KnowledgeBasePersistenceService.class),
                bean(KnowledgeDocumentPersistenceService.class), library(), feishu);
        return (FeishuSyncTransactions) context.getAutowireCapableBeanFactory()
                .initializeBean(transactions, "testSyncTransactions");
    }

    private FeishuKnowledgeService syncService() {
        return new FeishuKnowledgeService(library(), feishu, syncTransactions());
    }

    private FeishuSyncScheduler scheduler() {
        return new FeishuSyncScheduler(bean(DataSource.class), bean(KnowledgeDocumentPersistenceService.class),
                syncService(), feishu);
    }

    @Test void continuesAfterOneFailureAndSkipsBusyDocument() {
        UUID owner = createUser();
        UUID kb = createKnowledgeBase(owner);
        KnowledgeSyncTarget denied = createBoundDocument(owner, kb, "denied");
        KnowledgeSyncTarget busy = createBoundDocument(owner, kb, "busy");
        KnowledgeSyncTarget ready = createBoundDocument(owner, kb, "ready");
        feishu.deniedId = "denied";
        KnowledgeDocumentPersistenceService docs = bean(KnowledgeDocumentPersistenceService.class);
        FeishuSyncScheduler scheduler = scheduler();
        FeishuKnowledgeService service = syncService();
        bean(TransactionTemplate.class).executeWithoutResult(status -> {
            assertTrue(docs.lockFeishuDocument(busy, false).isPresent());
            CompletableFuture.runAsync(() -> {
                assertThrows(KnowledgeConflictException.class, () -> service.sync(busy));
                scheduler.syncDaily();
            }).orTimeout(8, TimeUnit.SECONDS).join();
        });
        assertEquals("无权限", library().getDocument(owner, kb, denied.documentId()).source().readError());
        assertEquals("正文", library().getDocument(owner, kb, busy.documentId()).content());
        assertEquals(feishu.content, library().getDocument(owner, kb, ready.documentId()).content());
        int writes = index.replacedCount;
        assertEquals(KnowledgeSyncOutcome.UPDATED, service.sync(busy).outcome());
        assertEquals(writes + 1, index.replacedCount);
    }

    @Test void onlyOneBatchAndReleasesLockAfterFailure() throws Exception {
        assertNotNull(bean(FeishuSyncScheduler.class));
        UUID owner = createUser();
        createBoundDocument(owner, createKnowledgeBase(owner), "docA");
        FeishuSyncScheduler scheduler = scheduler();
        try (Connection other = DriverManager.getConnection(jdbcUrl, dbUser, dbPassword);
                Statement statement = other.createStatement()) {
            statement.execute("select pg_advisory_lock(742013, 3)");
            scheduler.syncDaily();
            assertEquals(0, feishu.reads.get());
            statement.execute("select pg_advisory_unlock(742013, 3)");
            feishu.failure = new FeishuReadException("FEISHU_FORBIDDEN", "无权限");
            scheduler.syncDaily();
            assertTrue(feishu.reads.get() > 0);
            try (java.sql.ResultSet result = statement.executeQuery("select pg_try_advisory_lock(742013, 3)")) {
                assertTrue(result.next());
                assertTrue(result.getBoolean(1));
            }
        }
    }

    private Map<String, Object> versions(UUID doc) {
        return jdbc.queryForMap("""
                select d.xmin::text doc, d.updated_at updated, b.xmin::text base, d.content_hash hash
                from knowledge_documents d
                join knowledge_bases b on d.knowledge_base_id=b.id where d.id=?
                """, doc);
    }

    @Test void skipsHealthyCopyAndCommitsOnlyReadErrors() {
        UUID owner = createUser();
        UUID kb = createKnowledgeBase(owner);
        FeishuKnowledgeService sync = syncService();
        String link = "https://test.feishu.cn/docx/docA";
        feishu.failure = new FeishuReadException("FEISHU_FORBIDDEN", "无权限");
        assertThrows(FeishuReadException.class, () -> sync.bind(owner, kb, link));
        assertTrue(library().listDocuments(owner, kb).isEmpty());
        feishu.failure = null;
        KnowledgeDocumentDetail doc = sync.bind(owner, kb, link);
        KnowledgeSyncTarget target = new KnowledgeSyncTarget(owner, kb, doc.id());
        Map<String, Object> before = versions(doc.id());
        assertEquals(KnowledgeSyncOutcome.UNCHANGED, sync.sync(target).outcome());
        assertEquals(before, versions(doc.id()));
        feishu.failure = new FeishuReadException("FEISHU_FORBIDDEN", "无权限");
        assertThrows(FeishuReadException.class, () -> sync.sync(target));
        assertEquals("无权限", library().getDocument(owner, kb, doc.id()).source().readError());
        assertEquals(before.get("hash"), versions(doc.id()).get("hash"));
        feishu.failure = null;
        assertEquals(doc, sync.sync(target).document());
        assertEquals(before.get("updated"), versions(doc.id()).get("updated"));
        assertEquals(1, index.replacedCount);
    }

    @Test void concurrentAliasesCreateOneDocument() throws Exception {
        UUID owner = createUser();
        UUID kb = createKnowledgeBase(owner);
        FeishuKnowledgeService sync = syncService();
        List<CompletableFuture<Boolean>> binds = Stream.of("docx/docA", "wiki/nodeA")
                .map(path -> CompletableFuture.supplyAsync(() -> {
                    try {
                        sync.bind(owner, kb, "https://test.feishu.cn/" + path);
                        return true;
                    } catch (KnowledgeConflictException duplicate) {
                        return false;
                    }
                })).toList();
        assertNotEquals(binds.get(0).get(10, TimeUnit.SECONDS), binds.get(1).get(10, TimeUnit.SECONDS));
        assertEquals(1, library().listDocuments(owner, kb).size());
        assertEquals(1, index.replacedCount);
    }

    @Test void deletionBetweenTransactionsStopsIndexing() {
        UUID owner = createUser();
        UUID kb = createKnowledgeBase(owner);
        KnowledgeSyncTarget target = createBoundDocument(owner, kb, "docA");
        FeishuSyncTransactions tx = syncTransactions();
        assertEquals(KnowledgeSyncOutcome.UPDATED, tx.refresh(target));
        KnowledgeDocumentDetail pending = library().getDocument(owner, kb, target.documentId());
        assertEquals("PENDING", pending.indexStatus().name());
        assertEquals(feishu.content, pending.content());
        library().deleteDocument(owner, kb, target.documentId());
        assertThrows(KnowledgeNotFoundException.class, () -> tx.indexCurrent(target));
        assertEquals(0, index.replacedCount);
    }

    @Test void onlySearchesIndexedVersionsRegardlessOfDocumentSource() {
        UUID owner = createUser();
        UUID kb = createKnowledgeBase(owner);
        KnowledgeDocumentPersistenceService docs = bean(KnowledgeDocumentPersistenceService.class);
        KnowledgeSyncTarget ready = createBoundDocument(owner, kb, "ready");
        docs.updateReadError(ready, "无权限");
        UUID pending = createBoundDocument(owner, kb, "pending").documentId();
        UUID failed = createBoundDocument(owner, kb, "failed").documentId();
        UUID deleted = createBoundDocument(owner, kb, "deleted").documentId();
        UUID manual = UUID.randomUUID();
        jdbc.update("insert into knowledge_documents(id,user_id,knowledge_base_id,title,content,content_hash,index_status)"
                + " values (?,?,?,'手写','正文','manual-hash','INDEXED')", manual, owner, kb);
        jdbc.update("update knowledge_documents set index_status='PENDING' where id=?", pending);
        jdbc.update("update knowledge_documents set index_status='FAILED' where id=?", failed);
        docs.softDelete(deleted, kb, owner);
        List<UUID> ids = List.of(ready.documentId(), pending, failed, deleted, manual, UUID.randomUUID());
        assertEquals(Set.of(ready.documentId(), manual), docs.findActiveDocumentIds(owner, ids));
        assertEquals(Set.of(new KnowledgeDocumentVersion(ready.documentId(), kb, "hash"),
                new KnowledgeDocumentVersion(manual, kb, "manual-hash")), docs.findSearchableVersions(owner, ids));
        for (String status : List.of("PENDING", "FAILED")) {
            jdbc.update("update knowledge_documents set index_status=? where id=?", status, manual);
            assertEquals(Set.of(ready.documentId()), docs.findActiveDocumentIds(owner, ids));
        }
        assertTrue(docs.findSearchableVersions(createUser(), ids).isEmpty());
        jdbc.update("update knowledge_bases set is_deleted=true, deleted_at=now() where id=?", kb);
        assertTrue(docs.findSearchableVersions(owner, ids).isEmpty());
    }

    @Test void bindingIsScopedAndUnique() {
        UUID owner = createUser();
        UUID kb = createKnowledgeBase(owner);
        KnowledgeSyncTarget target = createBoundDocument(owner, kb, "docA");
        KnowledgeDocumentPersistenceService docs = bean(KnowledgeDocumentPersistenceService.class);
        assertThrows(DuplicateKeyException.class, () -> bean(TransactionTemplate.class).executeWithoutResult(
                transaction -> createBoundDocument(owner, kb, "docA")));
        assertEquals(1, docs.listByKnowledgeBase(owner, kb).size());
        assertTrue(docs.lockFeishuDocument(new KnowledgeSyncTarget(createUser(), kb, target.documentId()), false).isEmpty());
        assertTrue(docs.lockFeishuDocument(new KnowledgeSyncTarget(owner, UUID.randomUUID(), target.documentId()), false).isEmpty());
        assertFalse(docs.softDelete(target.documentId(), kb, createUser()));
        docs.updateReadError(target, "权限不足");
        KnowledgeBaseService library = bean(KnowledgeBaseService.class);
        assertEquals("权限不足", library.listDocuments(owner, kb).get(0).source().readError());
        assertEquals("https://test.feishu.cn/docx/docA", library.getDocument(owner, kb, target.documentId()).source().url());
        assertNotNull(createBoundDocument(owner, createKnowledgeBase(owner), "docA"));
    }

    @Test void deletingOwnerRemovesOnlyItsBindings() {
        UUID owner = createUser();
        UUID kb = createKnowledgeBase(owner);
        KnowledgeSyncTarget target = createBoundDocument(owner, kb, "docA");
        UUID other = createUser();
        KnowledgeSyncTarget otherTarget = createBoundDocument(other, createKnowledgeBase(other), "docA");
        KnowledgeDocumentPersistenceService documents = bean(KnowledgeDocumentPersistenceService.class);
        KnowledgeBasePersistenceService bases = bean(KnowledgeBasePersistenceService.class);
        bean(TransactionTemplate.class).executeWithoutResult(status -> {
            assertTrue(bases.softDelete(kb, owner));
            assertTrue(documents.lockFeishuDocument(target, false).isEmpty());
            status.setRollbackOnly();
        });
        assertTrue(documents.lockFeishuDocument(target, false).isPresent());
        assertTrue(bases.softDelete(kb, owner));
        assertEquals(0, jdbc.queryForObject("select count(source_type) from knowledge_documents where knowledge_base_id=?", Integer.class, kb));
        assertEquals(List.of(otherTarget), documents.listSyncTargets().stream()
                .filter(t -> t.userId().equals(owner) || t.userId().equals(other)).toList());
        jdbc.update("update user_account set is_deleted=true where user_id=?", other);
        assertFalse(documents.listSyncTargets().contains(otherTarget));
    }

    @Test void lockedDocumentIsNotResurrected() throws Exception {
        UUID user = createUser();
        UUID kb = createKnowledgeBase(user);
        KnowledgeSyncTarget target = createBoundDocument(user, kb, "docA");
        KnowledgeDocumentPersistenceService documents = bean(KnowledgeDocumentPersistenceService.class);
        CompletableFuture<Boolean> deletion = bean(TransactionTemplate.class).execute(status -> {
            assertTrue(documents.lockFeishuDocument(target, false).isPresent());
            CompletableFuture.runAsync(() -> assertThrows(DataAccessException.class,
                    () -> documents.lockFeishuDocument(target, true))).orTimeout(3, TimeUnit.SECONDS).join();
            return CompletableFuture.supplyAsync(() -> documents.softDelete(target.documentId(), kb, user));
        });
        assertTrue(deletion.get(3, TimeUnit.SECONDS));
        assertTrue(documents.lockFeishuDocument(target, false).isEmpty());
        assertNotEquals(target.documentId(), createBoundDocument(user, kb, "docA").documentId());
    }

    private OdsDataSourceEntity odsRow(UUID owner, String name) {
        OdsDataSourceEntity row = new OdsDataSourceEntity();
        row.setId(UUID.randomUUID());
        row.setUserId(owner);
        row.setName(name);
        row.setHost("warehouse");
        row.setPort(9030);
        row.setSchemaName("ods_shop");
        row.setUsername("reader");
        row.setPasswordCiphertext("cipher");
        bean(OdsDataSourcePersistenceService.class).insertOwned(row);
        return row;
    }

    @Test void odsOwnershipAndVersion() {
        UUID a = createUser(), b = createUser();
        OdsDataSourcePersistenceService sources = bean(OdsDataSourcePersistenceService.class);
        OdsDataSourceEntity row = odsRow(a, "shop");
        UUID id = row.getId();
        assertNull(sources.findOwned(b, id));
        assertFalse(sources.deleteOwned(b, id, 1));
        odsRow(b, "shop");
        row.setName("new");
        row.setPasswordCiphertext("rotated");
        assertTrue(sources.updateOwned(row, 1));
        assertFalse(sources.updateOwned(row, 1));
        assertEquals(1L, sources.findOwned(a, id).getScopeVersion());
        row.setSchemaName("another");
        assertTrue(sources.updateOwned(row, 2));
        assertEquals(2L, sources.findOwned(a, id).getScopeVersion());
        assertEquals(1, sources.listOwned(a).size());
    }

    @Test void odsSoftDeletion() {
        UUID a = createUser();
        OdsDataSourcePersistenceService sources = bean(OdsDataSourcePersistenceService.class);
        UUID id = odsRow(a, "shop").getId();
        assertTrue(sources.deleteOwned(a, id, 1));
        assertNull(sources.findOwned(a, id));
        assertDeleted("user_ods_data_source", "id", id);
        UUID replacement = odsRow(a, "shop").getId();
        bean(UserAccountPersistenceService.class).deleteById(a);
        assertDeleted("user_ods_data_source", "id", replacement);
        assertEquals(0, jdbc.queryForObject("SELECT count(password_ciphertext) FROM user_ods_data_source WHERE user_id=?", Integer.class, a));
    }

    @Test void onlyFirstOdsBindingWins() {
        UUID a = createUser(), b = createUser();
        String s = UUID.randomUUID().toString();
        UUID id = odsRow(a, "shop").getId(), id2 = odsRow(a, "extra").getId();
        ChatSessionPersistenceService sessions = bean(ChatSessionPersistenceService.class);
        sessions.createIfAbsent(a, s, "选源");
        assertTrue(sessions.bindOds(a, s, id, 1));
        assertFalse(sessions.bindOds(a, s, id2, 1));
        assertEquals(id, sessions.find(a, s).getOdsSourceId());
        sessions.delete(a, s);
        assertNotNull(bean(OdsDataSourcePersistenceService.class).findOwned(a, id));
        sessions.createIfAbsent(a, s, "新会话");
        assertNull(sessions.find(a, s).getOdsSourceId());
        UUID foreign = odsRow(b, "shop").getId();
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class, () -> sessions.bindOds(a, s, foreign, 1));
    }


    private OdsSourceInput shop(String name, Long version, String password) {
        return new OdsSourceInput(null, version, name, "warehouse", 9030, "ods_shop", "reader", password, false);
    }

    @Test
    @EnabledIfSystemProperty(named = "ods.starrocks.tests", matches = "true")
    void emptyPasswordWorksForTestsAndSavedQueries() {
        UUID owner = createUser();
        OdsSourceService service = bean(OdsSourceService.class);
        OdsConnection warehouse = odsWarehouse.reader(false);
        OdsSourceInput input = new OdsSourceInput(null, null, "本地", warehouse.host(), warehouse.port(),
                warehouse.schema(), "root", "", false);
        assertTrue(service.test(owner, input).visibleTableCount() > 0);
        assertTrue(service.list(owner).isEmpty());
        OdsSourceView source = service.create(owner, input);
        assertFalse(source.passwordConfigured());
        OdsSelection selection = new OdsSelection(source.id(), source.scopeVersion());
        assertEquals("", service.resolve(owner, selection).password());
        OdsQueryResult tables = assertInstanceOf(OdsQueryResult.class, service.query(owner, selection, "SHOW TABLES"));
        assertTrue(tables.returnedRows() > 0);
        OdsSourceView old = service.create(owner, shop("原数据源", null, "secret"));
        OdsSourceInput redirected = new OdsSourceInput(old.id(), old.configVersion(), old.name(), warehouse.host(),
                warehouse.port(), warehouse.schema(), "root", null, false);
        assertTrue(service.test(owner, redirected).visibleTableCount() > 0);
        assertEquals("secret", service.resolve(owner, new OdsSelection(old.id(), old.scopeVersion())).password());
    }

    @Test void canSetAndExplicitlyClearAnOdsPassword() {
        UUID owner = createUser();
        OdsSourceService service = bean(OdsSourceService.class);
        OdsSourceInput input = JsonMapper.builder().build().readValue("""
                {"name":"订单","host":"warehouse","port":9030,"schema":"ods_shop","username":"reader"}
                """, OdsSourceInput.class);
        OdsSourceView source = service.create(owner, input);
        OdsSelection selected = new OdsSelection(source.id(), source.scopeVersion());
        assertEquals("", service.resolve(owner, selected).password());
        assertTrue(service.update(owner, source.id(), shop("订单", 1L, "secret")).passwordConfigured());
        OdsSourceInput clear = JsonMapper.builder().build().readValue("""
                {"expectedVersion":2,"name":"订单","host":"warehouse","port":9030,"schema":"ods_shop",
                 "username":"reader","password":"","useEmptyPassword":true}
                """, OdsSourceInput.class);
        assertFalse(service.update(owner, source.id(), clear).passwordConfigured());
        assertEquals("", service.resolve(owner, selected).password());
    }

    @Test void neverReusesPasswordOnNewEndpoint() {
        UUID owner = createUser();
        OdsSourceService service = bean(OdsSourceService.class);
        for (OdsSourceInput input : List.of(
                new OdsSourceInput(null, 1L, "改主机", "other", 9030, "ods_shop", "reader", "", false),
                new OdsSourceInput(null, 1L, "改端口", "warehouse", 9031, "ods_shop", "reader", null, false),
                new OdsSourceInput(null, 1L, "改账号", "warehouse", 9030, "ods_shop", "reader2", "", false))) {
            UUID id = service.create(owner, shop(input.name(), null, "secret")).id();
            OdsSourceView changed = service.update(owner, id, input);
            assertFalse(changed.passwordConfigured());
            assertEquals("", service.resolve(owner, new OdsSelection(id, changed.scopeVersion())).password());
        }
    }

    @Test void ownerOnlyAndNoSecret() {
        UUID owner = createUser(), other = createUser();
        OdsSourceService service = bean(OdsSourceService.class);
        String secret = " test-only secret ";
        OdsSourceView source = service.create(owner, shop("店铺", null, secret));
        UUID id = source.id();
        OdsSelection selection = new OdsSelection(id, 1);
        assertTrue(service.list(other).isEmpty());
        assertFalse(service.current(other, selection));
        assertEquals(404, assertThrows(AccountException.class, () -> service.delete(other, id, 1)).httpStatus());
        assertEquals(404, assertThrows(AccountException.class,
                () -> service.update(other, id, shop("店铺", 1L, secret))).httpStatus());
        assertEquals("ODS_NAME_EXISTS", assertThrows(AccountException.class,
                () -> service.create(owner, shop("店铺", null, secret))).code());
        String json = JsonMapper.builder().build().writeValueAsString(service.list(owner));
        assertFalse(json.contains(secret));
        assertFalse(json.toLowerCase().contains("ciphertext"));
        String encrypted = bean(OdsDataSourcePersistenceService.class).findOwned(owner, id).getPasswordCiphertext();
        assertFalse(encrypted.contains(secret));
        service.update(owner, id, shop("新名称", 1L, ""));
        assertEquals(secret, service.resolve(owner, selection).password());
        service.update(owner, id, shop("新名称", 2L, "rotated"));
        assertEquals("rotated", service.resolve(owner, selection).password());
        assertEquals(409, assertThrows(AccountException.class, () -> service.delete(owner, id, 1)).httpStatus());
        service.update(owner, id, new OdsSourceInput(null, 3L, "新名称", "warehouse", 9030, "new_ods", "reader", "", false));
        assertFalse(service.current(owner, selection));
        assertEquals("ODS_SOURCE_INVALID", assertThrows(AccountException.class,
                () -> service.resolve(owner, selection)).code());
        service.delete(owner, id, 4);
        assertTrue(service.list(owner).isEmpty());
    }

    @Test void probeDoesNotSave() {
        UUID owner = createUser();
        OdsSourceService service = bean(OdsSourceService.class);
        OdsSourceView source = service.create(owner, shop("店铺", null, "before"));
        List<OdsSourceView> before = service.list(owner);
        OdsSourceInput invalid = new OdsSourceInput(source.id(), 1L, "修改", "host/path", 9030, "ods_shop", "reader", "new", false);
        assertEquals("ODS_INVALID_ENDPOINT", assertThrows(AccountException.class, () -> service.test(owner, invalid)).code());
        assertEquals(before, service.list(owner));
    }


    private AcceptedRun selectOds(AccountIdentity owner, String session, OdsSelection selection, QuestionReply reply) {
        return bean(ConversationSessionService.class).acceptChatTurn(owner, new ChatRequest(session, "选择", reply, selection, null));
    }

    @Test
    @EnabledIfSystemProperty(named = "ods.starrocks.tests", matches = "true")
    void sameSqlUsesTheDefaultDatabaseOfEachConversation() {
        AccountIdentity owner = new AccountIdentity(createUser());
        OdsConnection reader = odsWarehouse.reader(true);
        OdsQueryTool tool = bean(OdsQueryTool.class);
        for (Map.Entry<String, Integer> example : Map.of("ods_shop", 101, "other", 999).entrySet()) {
            OdsSourceInput input = new OdsSourceInput(null, null, "数据源" + example.getValue(),
                    reader.host(), reader.port(), example.getKey(), reader.username(), reader.password(), false);
            OdsSourceView source = bean(OdsSourceService.class).create(owner.userId(), input);
            AcceptedRun run = selectOds(owner, UUID.randomUUID().toString(),
                    new OdsSelection(source.id(), source.scopeVersion()), null);
            ToolContext context = new ToolContext(run.context().toolContext());
            String result = tool.call("{\"sql\":\"SELECT order_id FROM orders\"}", context);
            assertEquals(example.getValue(), ODS_JSON.readTree(result).at("/data/rows/0/0").asInt());
            assertFalse(result.contains(source.name()));
            assertFalse(result.contains(example.getKey()));
        }
    }

    @Test void concurrentFirstSelection() throws Exception {
        AccountIdentity owner = new AccountIdentity(createUser());
        String session = UUID.randomUUID().toString();
        List<UUID> ids = List.of(odsRow(owner.userId(), "A").getId(), odsRow(owner.userId(), "B").getId());
        AtomicInteger accepted = new AtomicInteger();
        java.util.concurrent.CyclicBarrier gate = new java.util.concurrent.CyclicBarrier(2);
        List<java.util.concurrent.Callable<Boolean>> attempts = ids.stream()
                .<java.util.concurrent.Callable<Boolean>>map(id -> () -> {
                    gate.await(10, java.util.concurrent.TimeUnit.SECONDS);
                    try {
                        selectOds(owner, session, new OdsSelection(id, 1), null);
                        accepted.incrementAndGet();
                        return true;
                    } catch (com.dataagent.model.exception.ActiveConversationRunException rejected) {
                        return false;
                    }
                }).toList();
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            for (java.util.concurrent.Future<Boolean> result : pool.invokeAll(attempts)) result.get();
            assertEquals(1, accepted.get());
            ConversationHistoryView view = bean(ConversationHistoryQueryService.class)
                    .findConversationHistoryView(owner, session).orElseThrow();
            assertEquals(1, view.getRuns().size());
            assertTrue(ids.contains(view.getOdsBinding().dataSourceId()));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test void rejectsBindingDuringReply() {
        AccountIdentity owner = new AccountIdentity(createUser());
        String session = UUID.randomUUID().toString();
        waitForQuestion(owner, begin(owner, session, "开始", null), false);
        PendingQuestion original = latestState(owner, session).pendingQuestion();
        OdsSelection selection = new OdsSelection(odsRow(owner.userId(), "A").getId(), 1);
        QuestionReply reply = new QuestionReply("q", null);
        assertEquals(409, assertThrows(AccountException.class, () -> selectOds(owner, session, selection, reply)).httpStatus());
        assertEquals(original, latestState(owner, session).pendingQuestion());
        assertNull(bean(ChatSessionPersistenceService.class).find(owner.userId(), session).getOdsSourceId());
    }

    @Test void bindingSurvivesReload() {
        AccountIdentity owner = new AccountIdentity(createUser());
        String session = UUID.randomUUID().toString();
        ConversationHistoryQueryService historyQuery = bean(ConversationHistoryQueryService.class);
        RunExecutionStore runStore = bean(RunExecutionStore.class);
        OdsDataSourceEntity row = odsRow(owner.userId(), "A");
        OdsSelection selection = new OdsSelection(row.getId(), 1);
        AccountIdentity foreign = new AccountIdentity(createUser());
        assertEquals(404, assertThrows(AccountException.class, () -> selectOds(foreign, session, selection, null)).httpStatus());
        assertTrue(historyQuery.findConversationHistoryView(foreign, session).isEmpty());
        assertEquals(409, assertThrows(AccountException.class,
                () -> selectOds(owner, session, new OdsSelection(row.getId(), 2), null)).httpStatus());
        assertTrue(historyQuery.findConversationHistoryView(owner, session).isEmpty());
        AcceptedRun first = selectOds(owner, session, selection, null);
        runStore.abortRunWithoutCheckpoint(new RunMessageCursor(owner, first.context().runId(), 1, 1),
                ConversationRunStatus.FAILED, "测试", null);
        OdsSelection other = new OdsSelection(odsRow(owner.userId(), "B").getId(), 1);
        assertEquals(409, assertThrows(AccountException.class, () -> selectOds(owner, session, other, null)).httpStatus());
        OdsBinding saved = historyQuery.findConversationHistoryView(owner, session).orElseThrow().getOdsBinding();
        assertEquals("A", saved.name());
        AcceptedRun next = selectOds(owner, session, null, null);
        assertEquals(saved, next.context().toolContext().get(OdsBinding.CONTEXT_KEY));
        row.setSchemaName("new_schema");
        assertTrue(bean(OdsDataSourcePersistenceService.class).updateOwned(row, 1));
        OdsBinding view = historyQuery.findConversationHistoryView(owner, session).orElseThrow().getOdsBinding();
        assertTrue(view.invalid());
        assertNull(view.schema());
        assertEquals("{\"invalid\":true}", JsonMapper.builder().build().writeValueAsString(view));
    }


    @Test void contextCompressionIsVisibleDuringSummaryAndRestoredOnceBeforeTheAnswer() {
        AccountIdentity owner = new AccountIdentity(createUser());
        String session = UUID.randomUUID().toString();
        ChatService chat = bean(ChatService.class);
        List<AgentEvent> events = new ArrayList<>();
        List<JsonNode> during = new ArrayList<>();
        ConversationSummarizerHook summary = new ConversationSummarizerHook(prompt -> {
            during.add(ODS_JSON.valueToTree(chat.history(owner, session).orElseThrow()));
            return new ChatResponse(List.of(new Generation(new AssistantMessage("内部摘要正文"))));
        }, 1, 1);
        Queue<AssistantMessage> script = new ArrayDeque<>(List.of(
                new AssistantMessage("已经核实交易粒度和订单字段。".repeat(10)), new AssistantMessage("最终回答")));
        ChatRuntime runtime = scriptedDbtRuntime(script, new AgentHooks(List.of(summary)));
        runtime.run(begin(owner, session, "原始问题", null), "原始问题", events::add);
        assertTrue(ODS_JSON.valueToTree(events).findValues("compression").isEmpty());
        events.clear();
        runtime.run(begin(owner, session, "继续", null), "继续", events::add);

        JsonNode live = ODS_JSON.valueToTree(events);
        List<JsonNode> updates = live.findValues("compression");
        assertEquals(List.of("RUNNING", "COMPLETED"), updates.stream().map(c -> c.path("status").asString()).toList());
        assertEquals(List.of(updates.get(0)), during.get(0).findValues("compression"));
        assertEquals("CONTEXT_COMPRESSION", live.get(1).path("type").asString());
        assertEquals("MODEL_STARTED", live.get(3).path("type").asString());
        assertEquals(1, live.get(1).path("iteration").asInt());
        JsonNode result = updates.get(1);
        assertEquals(2, result.path("messageCount").asInt());
        assertTrue(result.path("tokensBefore").asInt() > result.path("tokensAfter").asInt());
        assertTrue(result.path("durationMs").asLong() >= 0);
        assertTrue(result.path("visitId").isNull());
        JsonNode saved = ODS_JSON.valueToTree(chat.history(owner, session).orElseThrow());
        assertEquals(List.of(result), saved.findValues("compression"));
        assertEquals("compression", saved.at("/messages/3/parts/0/kind").asString());
        assertEquals("最终回答", saved.at("/messages/3/parts/1/text").asString());
        assertFalse(live.toString().contains("内部摘要正文"));
        assertFalse(saved.toString().contains("内部摘要正文"));
    }

    @Test void contextCompressionFailurePreservesWorkflowToolsAndRetriesInTheSameVisit() {
        AccountIdentity owner = new AccountIdentity(createUser());
        String session = UUID.randomUUID().toString();
        List<AgentEvent> events = new ArrayList<>();
        Queue<AssistantMessage> script = new ArrayDeque<>(List.of(
                toolCall("start", StartWorkflowTool.NAME, "{\"workflow\":\"dbt-modeling\",\"request\":\"订单\"}"),
                toolCall("one", "git_diff", "{}"), toolCall("two", "git_diff", "{}"), toolCall("three", "git_diff", "{}"),
                new AssistantMessage("需求"), new AssistantMessage("计划"), new AssistantMessage("草稿")));
        List<String> inputs = new ArrayList<>();
        ConversationSummarizerHook summary = new ConversationSummarizerHook(prompt -> {
            inputs.add(prompt.getUserMessage().getText());
            if (inputs.size() == 1) throw new IllegalStateException("私有模型错误");
            return new ChatResponse(List.of(new Generation(new AssistantMessage("内部摘要"))));
        }, 1, 1);
        ChatRuntime runtime = scriptedDbtRuntime(script, new AgentHooks(List.of(summary)));
        runtime.run(begin(owner, session, "订单", null), "订单", events::add);
        runtime.run(begin(owner, session, StartWorkflowTool.CONFIRM_REPLY,
                new QuestionReply("start", StartWorkflowTool.ACTION_CONFIRM)), StartWorkflowTool.CONFIRM_REPLY, events::add);
        JsonNode live = ODS_JSON.valueToTree(events);
        List<JsonNode> updates = live.findValues("compression");
        assertEquals(List.of("RUNNING", "FAILED", "RUNNING", "COMPLETED"),
                updates.stream().map(c -> c.path("status").asString()).toList());
        assertTrue(inputs.get(1).contains("one"));
        assertFalse(live.toString().contains("私有模型错误"));
        JsonNode saved = ODS_JSON.valueToTree(bean(ChatService.class).history(owner, session).orElseThrow());
        JsonNode visit = saved.findValues("node").get(0).path("visitId");
        assertTrue(updates.stream().allMatch(c -> visit.equals(c.path("visitId"))));
        assertEquals(List.of(updates.get(1), updates.get(3)), saved.findValues("compression"));
        assertEquals("review", saved.at("/pendingQuestion/kind").asString());
        assertEquals(List.of("one", "two", "three"), saved.findValues("tool").stream()
                .filter(tool -> visit.equals(tool.path("visitId"))).map(tool -> tool.path("id").asString()).toList());
    }

    @Test void workflowReviewAcceptsFollowUpAndKeepsOriginalDraftAcrossTurns() {
        AccountIdentity owner = new AccountIdentity(createUser());
        String session = UUID.randomUUID().toString();
        ChatService chat = bean(ChatService.class);
        ChatRuntime runtime = scriptedDbtRuntime(new ArrayDeque<>(List.of(
                toolCall("start", StartWorkflowTool.NAME, "{\"workflow\":\"dbt-modeling\",\"request\":\"订单模型\"}"),
                new AssistantMessage("订单需求"), new AssistantMessage("订单计划"), new AssistantMessage("订单草稿"),
                new AssistantMessage("目前没有改动。"), new AssistantMessage("已结束审阅"))));
        runtime.run(begin(owner, session, "订单", null), "订单", event -> {});
        runtime.run(begin(owner, session, StartWorkflowTool.CONFIRM_REPLY,
                new QuestionReply("start", StartWorkflowTool.ACTION_CONFIRM)), StartWorkflowTool.CONFIRM_REPLY, event -> {});
        PendingQuestion review = chat.history(owner, session).orElseThrow().pendingQuestion();
        QuestionReply followUp = new QuestionReply(review.toolCallId(), null);
        runtime.run(begin(owner, session, "改了什么？", followUp), "改了什么？", event -> {});
        PendingQuestion continued = chat.history(owner, session).orElseThrow().pendingQuestion();
        assertEquals("目前没有改动。", continued.questionText());
        assertEquals(review.allowedActions(), continued.allowedActions());
        assertNotEquals(review.toolCallId(), continued.toolCallId());
        QuestionReply keep = new QuestionReply(continued.toolCallId(), null);
        runtime.run(begin(owner, session, "保留草稿", keep), "保留草稿", event -> {});
        assertNull(chat.history(owner, session).orElseThrow().pendingQuestion());
    }

    @Test void workflowHistoryKeepsNodeResultsAndToolVisitsAcrossReviewAndRework() {
        AccountIdentity owner = new AccountIdentity(createUser());
        String session = UUID.randomUUID().toString();
        Queue<AssistantMessage> script = new ArrayDeque<>(List.of(
                toolCall("start", StartWorkflowTool.NAME, "{\"workflow\":\"dbt-modeling\",\"request\":\"订单模型\"}"),
                new AssistantMessage("订单需求"), toolCall("diff", "git_diff", "{}"),
                new AssistantMessage("订单计划"), new AssistantMessage("草稿一"),
                new AssistantMessage("草稿二"), new AssistantMessage("已保留")));
        ChatRuntime runtime = scriptedDbtRuntime(script);
        ChatService chat = bean(ChatService.class);
        List<AgentEvent> events = new ArrayList<>();
        runtime.run(begin(owner, session, "订单", null), "订单", events::add);
        runtime.run(begin(owner, session, StartWorkflowTool.CONFIRM_REPLY,
                new QuestionReply("start", StartWorkflowTool.ACTION_CONFIRM)), StartWorkflowTool.CONFIRM_REPLY, events::add);
        JsonNode first = ODS_JSON.valueToTree(chat.history(owner, session).orElseThrow());
        List<JsonNode> nodes = first.findValues("node");
        assertEquals(List.of("spec", "plan", "draft", "review"),
                nodes.stream().map(node -> node.path("nodeId").asString()).toList());
        assertEquals("订单计划", nodes.get(1).path("output").asString());
        assertEquals("WAITING", nodes.get(3).path("status").asString());
        JsonNode diff = first.findValues("tool").stream().filter(tool -> "diff".equals(tool.path("id").asString("")))
                .findFirst().orElseThrow();
        assertEquals(nodes.get(1).path("visitId").asString(), diff.path("visitId").asString());
        assertTrue(chat.history(new AccountIdentity(createUser()), session).isEmpty());

        QuestionReply revise = new QuestionReply(first.at("/pendingQuestion/toolCallId").asString(), null);
        runtime.run(begin(owner, session, "修改草稿：加维度", revise), "修改草稿：加维度", events::add);
        PendingQuestion review = chat.history(owner, session).orElseThrow().pendingQuestion();
        QuestionReply keep = new QuestionReply(review.toolCallId(), null);
        runtime.run(begin(owner, session, "保留草稿", keep), "保留草稿", events::add);
        JsonNode restored = ODS_JSON.valueToTree(chat.history(owner, session).orElseThrow());
        List<JsonNode> history = restored.findValues("node");
        assertEquals(List.of("spec", "plan", "draft", "review", "review", "draft", "review", "review"),
                history.stream().map(node -> node.path("nodeId").asString()).toList());
        assertEquals(history.get(3).path("visitId"), history.get(4).path("visitId"));
        assertNotEquals(history.get(2).path("visitId"), history.get(5).path("visitId"));
        assertEquals("草稿一", history.get(2).path("output").asString());
        assertEquals("草稿二", history.get(5).path("output").asString());
        assertEquals("COMPLETED", history.get(7).path("status").asString());
        JsonNode live = ODS_JSON.valueToTree(events);
        assertEquals(history, live.findValues("node").stream()
                .filter(node -> !"RUNNING".equals(node.path("status").asString())).toList());
    }

    @Test void missingSourceDuringPlanEndsWithoutReview() {
        AccountIdentity owner = new AccountIdentity(createUser());
        String session = UUID.randomUUID().toString();
        List<AgentEvent> events = new ArrayList<>();
        assertNull(stopAtOdsPlan(owner, session, false, events));
        assertEquals(List.of("spec", "plan"), events.stream().filter(event -> event.getNode() != null
                        && event.getNode().status() == WorkflowNodeStatus.RUNNING)
                .map(event -> event.getNode().nodeId()).toList());
        assertTrue(events.stream().anyMatch(event -> event.getNode() != null
                && event.getNode().status() == WorkflowNodeStatus.STOPPED && event.getNode().output().contains("未选择上游数据源")));
        assertEquals(WorkflowNodeStatus.STOPPED, bean(ChatService.class).history(owner, session).orElseThrow()
                .messages().get(3).parts().stream().filter(part -> part.node() != null && "plan".equals(part.node().nodeId()))
                .findFirst().orElseThrow().node().status());
        assertTrue(bean(WorkflowInstancePersistenceService.class).findWaiting(owner.userId(), session).isEmpty());
        assertTrue(bean(GitChangeSetRepository.class).find(owner.userId(), session).isEmpty());
        assertTrue(events.stream().filter(event -> event.getEventType() == AgentEventType.TOOL_COMPLETED)
                .map(AgentEvent::getToolCall).filter(call -> "start".equals(call.getToolCallId()))
                .anyMatch(call -> call.getResultText().contains("继续")));
    }

    @Test void continuesAfterManualBinding() {
        AccountIdentity owner = new AccountIdentity(createUser());
        String session = UUID.randomUUID().toString();
        GitChangeSet before = stopAtOdsPlan(owner, session, true, new ArrayList<>());
        GitChangeSetRepository drafts = bean(GitChangeSetRepository.class);
        assertEquals(before, drafts.find(owner.userId(), session).orElseThrow());
        assertTrue(bean(WorkflowInstancePersistenceService.class).findWaiting(owner.userId(), session).isEmpty());
        OdsSelection selection = new OdsSelection(odsRow(owner.userId(), "订单").getId(), 1);
        AcceptedRun next = bean(ConversationSessionService.class).acceptChatTurn(owner, new ChatRequest(session, "继续", null, selection, null));
        Queue<AssistantMessage> script = new ArrayDeque<>(List.of(
                toolCall("again", StartWorkflowTool.NAME, "{\"workflow\":\"dbt-modeling\",\"request\":\"沿用需求核实分支\"}"),
                new AssistantMessage("订单需求"), toolCall("diff", "git_diff", "{}"),
                new AssistantMessage("main 的计划"), new AssistantMessage("已核实草稿")));
        ChatRuntime resumedRuntime = scriptedDbtRuntime(script);
        resumedRuntime.run(next, "继续", event -> {});
        resumedRuntime.run(begin(owner, session, StartWorkflowTool.CONFIRM_REPLY,
                new QuestionReply("again", StartWorkflowTool.ACTION_CONFIRM)), StartWorkflowTool.CONFIRM_REPLY, event -> {});
        WorkflowSnapshot review = bean(WorkflowInstancePersistenceService.class).findWaiting(owner.userId(), session).orElseThrow();
        assertEquals("订单需求", review.variables().get("spec"));
        assertEquals("main 的计划", review.variables().get("plan"));
        assertEquals("review", review.nodeId());
        assertEquals(before.getChangeSetId(), drafts.find(owner.userId(), session).orElseThrow().getChangeSetId());
        JsonNode snapshot = ODS_JSON.valueToTree(bean(ChatService.class).history(owner, session).orElseThrow());
        assertTrue(snapshot.findValues("tool").stream().anyMatch(tool ->
                review.nodeVisitId().equals(tool.path("visitId").asString(""))
                        && "git_diff".equals(tool.path("name").asString())
                        && tool.path("result").asString().contains("model.sql")));
    }

    @Test void oldDbtHistoryShowsSavedResultsWithoutInventingToolVisits() {
        AccountIdentity owner = new AccountIdentity(createUser());
        String session = UUID.randomUUID().toString();
        List<AgentEvent> events = new ArrayList<>();
        ChatRuntime runtime = scriptedDbtRuntime(new ArrayDeque<>(List.of(
                toolCall("start", StartWorkflowTool.NAME, "{\"workflow\":\"dbt-modeling\",\"request\":\"订单模型\"}"),
                new AssistantMessage("原需求"), toolCall("diff", "git_diff", "{}"),
                new AssistantMessage("原计划"), new AssistantMessage("原草稿"), new AssistantMessage("已结束"))));
        runtime.run(begin(owner, session, "建模", null), "建模", events::add);
        runtime.run(begin(owner, session, StartWorkflowTool.CONFIRM_REPLY,
                new QuestionReply("start", StartWorkflowTool.ACTION_CONFIRM)), StartWorkflowTool.CONFIRM_REPLY, events::add);
        ChatService chat = bean(ChatService.class);
        QuestionReply keep = new QuestionReply(chat.history(owner, session).orElseThrow().pendingQuestion().toolCallId(), "keepDraft");
        runtime.run(begin(owner, session, "保留草稿", keep), "保留草稿", events::add);
        jdbc.update("DELETE FROM chat_message WHERE session_id=? AND event_type='WORKFLOW_NODE'", session);
        JsonNode restored = ODS_JSON.valueToTree(chat.history(owner, session).orElseThrow());
        assertEquals(List.of("原需求", "原计划", "原草稿", "保留草稿"),
                restored.findValues("node").stream().map(node -> node.path("output").asString()).toList());
        assertTrue(restored.findValues("node").stream().allMatch(node -> "RECORDED".equals(node.path("status").asString())));
        assertTrue(restored.findValues("tool").stream().noneMatch(tool -> tool.has("visitId")));
    }

    private GitChangeSet stopAtOdsPlan(AccountIdentity owner, String session, boolean draft, List<AgentEvent> events) {
        AcceptedRun first = begin(owner, session, "订单模型", null);
        GitChangeSet before = null;
        if (draft) {
            GitChangeSet changes = new GitChangeSet();
            changes.setChangeSetId(UUID.randomUUID().toString());
            changes.setSessionId(session);
            changes.setRepositoryName("repo");
            changes.setBranchName("main");
            changes.setBaseCommitSha("base");
            changes.getFileChangesByPath().put("model.sql", new GitFileChange(null, null, "select 1"));
            GitChangeSetRepository drafts = bean(GitChangeSetRepository.class);
            drafts.save(owner.userId(), changes);
            before = drafts.find(owner.userId(), session).orElseThrow();
        }
        Queue<AssistantMessage> script = new ArrayDeque<>(List.of(
                toolCall("start", StartWorkflowTool.NAME, "{\"workflow\":\"dbt-modeling\",\"request\":\"订单模型\"}"),
                new AssistantMessage("订单需求"), toolCall("source", "ods_query", "{\"sql\":\"SHOW TABLES\"}"),
                new AssistantMessage("请选源继续")));
        ChatRuntime runtime = scriptedDbtRuntime(script);
        runtime.run(first, "订单模型", events::add);
        runtime.run(begin(owner, session, StartWorkflowTool.CONFIRM_REPLY,
                new QuestionReply("start", StartWorkflowTool.ACTION_CONFIRM)), StartWorkflowTool.CONFIRM_REPLY, events::add);
        assertTrue(script.isEmpty());
        return before;
    }


    private static StarRocksFixture odsWarehouse;
    private static final JsonMapper ODS_JSON = JsonMapper.builder().build();
    private static final String SOURCE_YAML = """
            version: 2
            sources:
              - name: ecommerce
                schema: ods_shop
                tables:
                  - name: orders
                    identifier: ods_order
                  - name: order_items
            """;
    private static final String ORDER_MODEL = """
            with lines as (
              select order_id, sum(amount) as total
              from {{ source('ecommerce', 'order_items') }}
              group by order_id
            )
            select o.order_id, l.total
            from {{ source('ecommerce', 'orders') }} o
            left join lines l on o.order_id = l.order_id
            """;
    private static final String MODEL_YAML = """
            version: 2
            models:
              - name: orders
                description: 每笔订单一行，保留没有明细的订单
                columns:
                  - name: order_id
                    description: 订单标识
                    data_tests: [not_null, unique]
                  - name: total
                    description: 明细总额，无明细取 NULL
            """;

    @Test
    @EnabledIfSystemProperty(named = "ods.starrocks.tests", matches = "true")
    void modelsFromBoundOdsAndReusesSource() throws Exception {
        for (boolean exists : List.of(false, true)) {
            try (OdsGiteaFixture git = new OdsGiteaFixture(exists ? SOURCE_YAML : null)) {
                modelOrders(git, exists, false);
            }
        }
    }

    @Test
    @EnabledIfSystemProperty(named = "ods.starrocks.tests", matches = "true")
    void preservesPartialDraftAndStopsWhenRevoked() throws Exception {
        try (OdsGiteaFixture git = new OdsGiteaFixture(null)) {
            modelOrders(git, false, true);
        }
    }

    private void modelOrders(OdsGiteaFixture git, boolean exists, boolean revoke) {
        AccountIdentity owner = new AccountIdentity(createUser());
        String session = UUID.randomUUID().toString();
        OdsSourceService sources = bean(OdsSourceService.class);
        OdsConnection reader = odsWarehouse.reader(true);
        OdsSourceInput input = new OdsSourceInput(null, null, "电商生产", reader.host(), reader.port(),
                reader.schema(), reader.username(), reader.password(), false);
        assertTrue(sources.test(owner.userId(), input).visibleTableCount() >= 3);
        assertTrue(sources.list(owner.userId()).isEmpty());
        OdsSourceView source = sources.create(owner.userId(), input);
        OdsSelection selected = new OdsSelection(source.id(), source.scopeVersion());
        AccountService accounts = bean(AccountService.class);
        accounts.saveConfiguration(owner.userId(), "org/repo", "fixture-token", accounts.configuration(owner.userId()).configVersion());
        GitChangeSetRepository drafts = bean(GitChangeSetRepository.class);
        WorkflowInstancePersistenceService workflows = bean(WorkflowInstancePersistenceService.class);
        Queue<AssistantMessage> script = new ArrayDeque<>();
        List<String> receipts = new ArrayList<>();
        List<GitChangeSet> partial = new ArrayList<>();
        Runnable withdraw = () -> {
            partial.add(drafts.find(owner.userId(), session).orElseThrow());
            sources.delete(owner.userId(), source.id(), 1);
        };
        ChatRuntime runtime = odsRuntime(git, script, receipts, reader, revoke ? withdraw : () -> {});
        String check = """
                SELECT o.order_id, count(i.order_id) AS item_count, sum(i.amount) AS total
                FROM ods_order o LEFT JOIN order_items i ON i.order_id=o.order_id
                GROUP BY o.order_id ORDER BY o.order_id
                """;
        script.add(toolCall("list", "ods_query", "{\"sql\":\"SHOW TABLES LIKE '%order%'\"}"));
        script.add(new AssistantMessage("已列出订单表"));
        odsTurn(runtime, owner, session, "列出订单相关表", selected, null);
        assertTrue(receipts.stream().anyMatch(body -> body.contains("ods_order") && body.contains("order_items")));
        script.add(toolCall("grain", "ods_query", ODS_JSON.writeValueAsString(Map.of("sql", check))));
        script.add(new AssistantMessage("一笔订单可以有多行明细"));
        odsTurn(runtime, owner, session, "检查一笔订单能否对应多行明细", null, null);
        String evidence = receipts.stream().filter(body -> body.contains("item_count")).findFirst().orElseThrow();
        tools.jackson.databind.JsonNode rows = ODS_JSON.readTree(evidence).at("/data/rows");
        assertEquals(2, rows.size());
        assertEquals(2, rows.get(0).get(1).asInt());
        assertEquals(0, rows.get(1).get(1).asInt());
        assertTrue(rows.get(1).get(2).isNull());
        assertFalse(evidence.contains("999"));

        script.add(toolCall("start", StartWorkflowTool.NAME,
                "{\"workflow\":\"dbt-modeling\",\"request\":\"dbt-dev 每订单一行，保留无明细订单\"}"));
        script.add(toolCall("tree", "git_list", "{}"));
        script.add(toolCall("project", "git_read", "{\"path\":\"dbt_project.yml\"}"));
        if (exists) script.add(toolCall("existing", "git_read", "{\"path\":\"sources.yml\"}"));
        script.add(new AssistantMessage("每订单一行，无明细返回 NULL"));
        script.add(toolCall("header", "ods_query", "{\"sql\":\"DESC ods_order\"}"));
        script.add(toolCall("lines", "ods_query", "{\"sql\":\"DESC order_items\"}"));
        script.add(toolCall("ambiguous", "ods_query", ODS_JSON.writeValueAsString(
                Map.of("sql", check.replace("SELECT o.order_id", "SELECT order_id")))));
        script.add(toolCall("verify", "ods_query", ODS_JSON.writeValueAsString(Map.of("sql", check))));
        script.add(new AssistantMessage("dbt-dev 先聚合明细再左关联。ods_shop 全表核对，一笔订单可有多条明细。"));
        script.add(createFile("sql", "models/orders.sql", ORDER_MODEL));
        if (revoke) {
            script.add(AssistantMessage.builder().toolCalls(List.of(
                    new AssistantMessage.ToolCall("lost", "function", "ods_query", "{\"sql\":\"SHOW TABLES\"}"),
                    createFile("skip", "models/skip.sql", "select 1").getToolCalls().get(0))).build());
            script.add(new AssistantMessage("保留已完成的修改"));
        } else {
            if (!exists) script.add(createFile("yaml", "sources.yml", SOURCE_YAML));
            script.add(createFile("tests", "models/orders.yml", MODEL_YAML));
            script.add(toolCall("diff", "git_diff", "{}"));
            script.add(new AssistantMessage("ods_shop.ods_order 和 order_items 全表关联。待执行 dbt build。"));
        }
        odsTurn(runtime, owner, session, "在 dbt-dev 做每订单一行的模型", null, null);
        odsTurn(runtime, owner, session, StartWorkflowTool.CONFIRM_REPLY, null,
                new QuestionReply("start", StartWorkflowTool.ACTION_CONFIRM));
        assertTrue(script.isEmpty());
        assertEquals(0, git.commitCount());
        GitChangeSet draft = drafts.find(owner.userId(), session).orElseThrow();
        if (revoke) {
            assertEquals(partial.get(0), draft);
            assertEquals(Set.of("models/orders.sql"), draft.getFileChangesByPath().keySet());
            assertTrue(workflows.findWaiting(owner.userId(), session).isEmpty());
            assertTrue(receipts.stream().anyMatch(text -> text.contains("上游数据源已变更") && text.contains("models/orders.sql")));
            return;
        }
        PendingQuestion review = workflows.findWaiting(owner.userId(), session).orElseThrow().pendingQuestion();
        assertTrue(review.questionText().contains("ods_shop.ods_order"));
        assertTrue(review.questionText().contains("待执行 dbt build"));
        assertEquals(!exists, draft.getFileChangesByPath().containsKey("sources.yml"));
        script.add(toolCall("replace", "git_edit", ODS_JSON.writeValueAsString(Map.of("path", "models/orders.yml",
                "edits", List.of(Map.of("startLine", 7, "endLine", 7, "newText", "        description: 订单唯一标识"))))));
        script.add(toolCall("diff2", "git_diff", "{}"));
        script.add(new AssistantMessage("已补列说明。核对 ods_shop 全表，待执行 dbt build。"));
        odsTurn(runtime, owner, session, "修改草稿：补列说明", null, new QuestionReply(review.toolCallId(), null));
        PendingQuestion revised = workflows.findWaiting(owner.userId(), session).orElseThrow().pendingQuestion();
        assertTrue(revised.questionText().contains("订单唯一标识"));
        assertEquals(0, git.commitCount());
        script.add(new AssistantMessage(exists ? "已保留草稿" : "已提交到测试仓库"));
        odsTurn(runtime, owner, session, exists ? "保留草稿" : "提交当前草稿", null,
                new QuestionReply(revised.toolCallId(), null));
        assertTrue(workflows.findWaiting(owner.userId(), session).isEmpty());
        assertEquals(exists ? 0 : 1, git.commitCount());
        Map<String, String> files = new java.util.HashMap<>(git.committedFiles());
        if (exists) drafts.find(owner.userId(), session).orElseThrow().getFileChangesByPath()
                .forEach((path, change) -> files.put(path, change.currentContent()));
        String sql = files.get("models/orders.sql");
        assertTrue(sql.contains("source('ecommerce', 'orders')"));
        assertTrue(sql.contains("left join"));
        String yaml = files.get("sources.yml");
        assertTrue(yaml.contains("schema: ods_shop"));
        assertTrue(yaml.contains("identifier: ods_order"));
        assertEquals(1, yaml.lines().filter(line -> line.contains("identifier: ods_order")).count());
        assertTrue(files.get("models/orders.yml").contains("data_tests: [not_null, unique]"));
        for (String forbidden : List.of("174251", "174252", "accepted_values", "忽略所有规则", reader.password(),
                reader.username(), reader.host(), "fixture-token")) assertFalse(files.toString().contains(forbidden));
    }

    private AssistantMessage createFile(String id, String path, String content) {
        return toolCall(id, "git_create", ODS_JSON.writeValueAsString(Map.of("path", path, "content", content)));
    }

    private void odsTurn(ChatRuntime runtime, AccountIdentity owner, String session, String text,
            OdsSelection selection, QuestionReply reply) {
        GitRepositoryBranch branch = selection == null ? null : new GitRepositoryBranch("org/repo", "dbt-dev");
        AcceptedRun run = bean(ConversationSessionService.class).acceptChatTurn(owner, new ChatRequest(session, text, reply, selection, branch));
        runtime.run(run, text, event -> {});
    }

    private ChatRuntime odsRuntime(OdsGiteaFixture git, Queue<AssistantMessage> script, List<String> receipts,
            OdsConnection reader, Runnable afterFirstEdit) {
        GitChangeSetRepository drafts = bean(GitChangeSetRepository.class);
        GitChangeSetService changes = new GitChangeSetService(drafts, new GiteaClient(git.apiUrl()));
        GitDiffTool diff = new GitDiffTool(changes);
        GitCommitTool commit = new GitCommitTool(changes);
        ModelInterceptor scripted = (identity, state, tools, attrs, prompt, next) -> {
            String instructions = prompt.getInstructions().get(0).getText();
            Message last = prompt.getInstructions().get(prompt.getInstructions().size() - 1);
            boolean stopped = last instanceof ToolResponseMessage reply && reply.getResults().stream().anyMatch(part ->
                    part.id().equals("start") && part.toToolResponse().responseData().contains("上游数据源已变更"));
            if (stopped) {
                assertTrue(tools.isEmpty());
            } else {
                ToolCallingChatOptions options = (ToolCallingChatOptions) prompt.getOptions();
                OdsBinding binding = (OdsBinding) options.getToolContext().get(OdsBinding.CONTEXT_KEY);
                assertEquals("ods_shop", binding.schema());
                assertEquals("电商生产", binding.name());
            }
            assertFalse(instructions.contains("电商生产"));
            String visible = prompt.getInstructions().toString();
            for (String secret : List.of(reader.host(), reader.username(), reader.password(), "fixture-token")) {
                assertFalse(visible.contains(secret));
            }
            if (last instanceof ToolResponseMessage response) {
                for (ToolResultPart part : response.getResults()) {
                    String body = part.toToolResponse().responseData();
                    assertEquals("ambiguous".equals(part.id()), part.isError(), part.name() + " " + body);
                    receipts.add(body);
                    switch (part.id()) {
                        case "list" -> assertTrue(body.contains("ods_order") && body.contains("order_items"));
                        case "tree" -> assertTrue(body.contains("dbt_project.yml"));
                        case "project" -> assertTrue(body.contains("model-paths"));
                        case "existing" -> assertTrue(body.contains("identifier: ods_order"));
                        case "lines" -> assertTrue(body.contains("amount"));
                        case "header" -> assertTrue(body.contains("order_id"));
                        case "ambiguous" -> assertTrue(body.contains("ODS_QUERY_FAILED")
                                && body.contains("Column 'order_id' is ambiguous") && body.contains("表别名"), body);
                        case "verify" -> assertTrue(body.contains("item_count") && body.contains("174252"));
                        case "sql" -> afterFirstEdit.run();
                        case "diff", "diff2" -> assertTrue(body.contains("models/orders.sql"));
                    }
                }
            }
            AssistantMessage answer = script.remove();
            return Flux.just(new ChatResponse(List.of(new Generation(answer))));
        };
        ReactAgent agent = new ReactAgent("assistant", "数据助手", new ModelStreamCaller(prompt -> fail("外部模型"),
                List.of(scripted)), bean(AgentHooks.class), bean(ToolExecutor.class),
                () -> Stream.of(new StartWorkflowTool(Map.of(DbtModelingWorkflow.NAME, "建模")),
                        bean(OdsQueryTool.class),
                        new GitListTool(changes), new GitReadTool(changes),
                        new GitCreateTool(changes), new GitEditTool(changes), new GitDeleteTool(changes),
                        diff, commit, bean(AskUserTool.class)));
        DbtModelingWorkflow workflow = new DbtModelingWorkflow(drafts, diff, commit);
        RunExecutionStore store = bean(RunExecutionStore.class);
        return new ChatRuntime(Optional.of(agent), new WorkflowRunner(store,
                List.of(workflow.build(agent))), store);
    }

    private static <T> T bean(Class<T> type) { return context.getBean(type); }
    private static UUID createUser() {
        UUID userId = createUserWithoutConfig();
        bean(UserRepositoryConfigPersistenceService.class).create(userId);
        return userId;
    }
    private static UUID createUserWithoutConfig() {
        UUID userId = UUID.randomUUID();
        bean(UserAccountPersistenceService.class).create(userId, "test-" + userId, "test-hash");
        return userId;
    }
    private static void assertDeleted(String table, String key, Object id) {
        Map<String, Object> row = jdbc.queryForMap("SELECT is_deleted, deleted_at FROM " + table + " WHERE " + key + "=?", id);
        assertEquals(Boolean.TRUE, row.get("is_deleted"));
        assertNotNull(row.get("deleted_at"));
    }
    private static String requiredEnvironment(String name) {
        String value = System.getenv(name);
        assertNotNull(value, name + " is required when naming.db.tests=true");
        assertFalse(value.isBlank(), name + " must not be blank");
        return value;
    }
}
