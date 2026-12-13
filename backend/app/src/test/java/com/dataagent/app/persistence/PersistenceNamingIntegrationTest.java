package com.dataagent.app.persistence;

import com.alibaba.fastjson2.JSON;
import com.dataagent.model.knowledge.KnowledgeDocumentVersion;
import com.dataagent.model.knowledge.KnowledgeSyncTarget;
import com.dataagent.persistence.entity.KnowledgeDocumentSourceEntity;
import com.dataagent.app.workflow.DbtModelingWorkflow;
import com.dataagent.model.account.AccountToolContext;
import com.dataagent.model.knowledge.KnowledgeSearchHit;
import com.dataagent.model.tool.AgentTool;
import com.dataagent.tool.git.GitCommitTool;
import com.dataagent.tool.git.GitDiscardTool;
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
import com.dataagent.model.agent.AgentState;
import com.dataagent.model.api.ChatRequest;
import com.dataagent.model.config.ChatProperties;
import com.dataagent.persistence.entity.UserAccountEntity;
import com.dataagent.persistence.entity.UserRepositoryConfigEntity;
import com.dataagent.persistence.entity.WorkflowInstanceEntity;
import com.dataagent.model.git.GitFileChange;
import com.dataagent.model.memory.MemoryItem;
import com.dataagent.model.memory.MemoryChange;
import com.dataagent.model.memory.MemoryDeleteArguments;
import com.dataagent.model.memory.MemorySearchResponse;
import com.dataagent.model.memory.MemorySnapshot;
import com.dataagent.model.memory.MemoryUpsertArguments;
import com.dataagent.model.memory.MemoryWriteResponse;
import com.dataagent.model.chat.UserAnswer;
import com.dataagent.model.exception.StaleQuestionReplyException;
import com.dataagent.runtime.agent.RunExecution;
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
import com.dataagent.app.AgentApplication;
import com.dataagent.app.PostgresConversationStore;
import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.PendingToolBatch;
import com.dataagent.model.chat.QuestionReply;
import com.dataagent.runtime.helper.ConversationTranscript;
import com.dataagent.runtime.agent.ChatRuntime;
import com.dataagent.runtime.agent.ModelStreamCaller;
import com.dataagent.runtime.agent.ReactAgent;
import com.dataagent.runtime.hook.AgentHooks;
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
import org.springframework.ai.chat.messages.part.ToolResultPart;
import com.dataagent.model.git.GitChangeSet;
import com.dataagent.model.git.GitChangeSetRepository;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.persistence.service.*;
import com.dataagent.runtime.persistence.ConversationStore;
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
    private static ConfigurableApplicationContext context;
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
        String passwordHash = new BCryptPasswordEncoder(4).encode("naming-test-only");
        context = SpringApplication.run(AgentApplication.class,
                "--spring.config.location=classpath:/naming-test.properties",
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
        PendingToolBatch pending = new PendingToolBatch(question, List.of(), null, "run-origin", 3);
        AgentState state = new AgentState(List.of(message), Map.of("node", "plan"));
        state.setPendingToolBatch(pending);
        bean(ChatCheckpointPersistenceService.class).put(userId, sessionId, runId, state);

        WorkflowSnapshot snapshot = WorkflowSnapshot.start("test-workflow", 1, "plan", Map.of("spec", "model"));
        WorkflowSnapshot binding = bean(WorkflowInstanceStore.class).start(new AccountIdentity(userId), sessionId, runId, snapshot);
        WorkflowInstanceEntity workflow = bean(WorkflowInstanceStore.class).getById(binding.instanceId());
        assertEquals("test-workflow", workflow.getWorkflowName());
        assertEquals("RUNNING", workflow.getWorkflowStatus());
        assertTrue(workflow.getWorkflowSnapshotJson().contains("plan"));

        bean(HistoryMessagePersistenceService.class).append(userId, sessionId, runId, new UserMessage("hello"));
        assertEquals("hello", bean(HistoryMessagePersistenceService.class).messagesByRun(userId, sessionId).get(runId).get(0).getText());

        assertTrue(bean(ChatRunPersistenceService.class).finish(userId, runId, ConversationRunStatus.COMPLETED, null));
        AgentState restored = latestState(new AccountIdentity(userId), sessionId);
        assertEquals(3, restored.getPendingToolBatch().originAssistantMessageSequence());
        assertEquals("plan", restored.getBusinessData().get("node"));
        assertTrue(jdbc.queryForObject("SELECT pending_question::text FROM chat_checkpoint WHERE run_id=?", String.class, runId)
                .contains("originAssistantSequence"));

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

        bean(ChatSessionPersistenceService.class).removeById(sessionId);
        assertNull(bean(ChatSessionPersistenceService.class).getById(sessionId));
        assertDeleted("chat_session", "session_id", sessionId);
        UUID deletedUser = createUser();
        bean(UserAccountPersistenceService.class).removeById(deletedUser);
        assertNull(bean(UserAccountPersistenceService.class).getById(deletedUser));
        assertDeleted("user_account", "user_id", deletedUser);
        UUID configuredUser = createUser();
        UserRepositoryConfigEntity configuration = new UserRepositoryConfigEntity();
        configuration.setUserId(configuredUser);
        configuration.setMetricStoreRepository("owner/repo");
        bean(UserRepositoryConfigPersistenceService.class).save(configuration);
        bean(UserRepositoryConfigPersistenceService.class).removeById(configuredUser);
        assertNull(bean(UserRepositoryConfigPersistenceService.class).getById(configuredUser));
        assertDeleted("user_repository_config", "user_id", configuredUser);
    }

    @Test void chatReplyPreservesCompletedReceiptsWhenClosingClaimedQuestion() {
        UUID userId = createUser();
        AccountIdentity identity = new AccountIdentity(userId);
        String sessionId = UUID.randomUUID().toString();
        PostgresConversationStore conversationStore = bean(PostgresConversationStore.class);
        RunExecution firstRun = begin(identity, sessionId, new UserMessage("start"), null);
        AssistantMessage batch = AssistantMessage.builder().toolCalls(List.of(
                new AssistantMessage.ToolCall("search", "function", "search", "{}"),
                new AssistantMessage.ToolCall("ask", "function", "ask_user", "{}"),
                new AssistantMessage.ToolCall("tail", "function", "search", "{}"))).build();
        ToolResultPart completedError = new ToolResultPart("search", "search", List.of(TextPart.of("original error")), true, null, Map.of());
        PendingQuestion question = new PendingQuestion("ask", "Continue?", List.of());
        PendingToolBatch pending = new PendingToolBatch(question, List.of(completedError), List.of("search", "ask_user"), firstRun.runId(), 1);
        AgentState state = new AgentState(List.of(batch, new SystemMessage("hook note")));
        state.setPendingToolBatch(pending);
        conversationStore.finishCompleted(identity, firstRun.runId(), 1, 1, state, batch);

        RunExecution claimed = begin(identity, sessionId, new UserMessage("yes"), new QuestionReply("ask", null));
        assertEquals("search", claimed.chatState().getPendingToolBatch().completedReceipts().get(0).id());
        AgentState closed = latestState(new AccountIdentity(userId), sessionId);
        assertNull(closed.getPendingToolBatch());
        assertEquals("hook note", closed.messages().get(2).getText());
        ToolResponseMessage receipts = (ToolResponseMessage) closed.messages().get(1);
        assertEquals(List.of("search", "ask", "tail"), receipts.getResults().stream().map(ToolResultPart::id).toList());
        assertTrue(receipts.getResults().get(0).isError());
        assertEquals("original error", receipts.getResults().get(0).toToolResponse().responseData());
        assertEquals("yes", receipts.getResults().get(1).toToolResponse().responseData());
        assertEquals("执行结果未确认，不自动重试", receipts.getResults().get(2).toToolResponse().responseData());
    }

    @Test void staleWorkflowCannotOverwriteAdvancedNode() {
        AccountIdentity owner = new AccountIdentity(createUser());
        String session = UUID.randomUUID().toString();
        PostgresConversationStore store = bean(PostgresConversationStore.class);
        String runId = begin(owner, session, new UserMessage("开始"), null).runId();
        WorkflowSnapshot initial = WorkflowSnapshot.start("test-workflow", 1, "plan", Map.of());
        WorkflowSnapshot current = store.startWorkflow(owner, session, runId, initial, 1, 1, 1, List.of());

        assertEquals(0L, current.instanceVersion());
        WorkflowSnapshot saved = store.advanceWorkflow(owner, runId, current, current.nextNode("review", Map.of()));
        assertEquals(1L, saved.instanceVersion());
        assertThrows(IllegalStateException.class,
                () -> store.advanceWorkflow(owner, runId, current, current.nextNode("draft", Map.of())));

        WorkflowInstanceEntity row = bean(WorkflowInstanceStore.class).getById(current.instanceId());
        assertEquals(1L, row.getInstanceVersion().longValue());
        assertEquals("review", JSON.parseObject(row.getWorkflowSnapshotJson()).getString("node"));
    }

    @Test void workflowRepliesKeepOriginalRunAndCorrectedSequenceAcrossTwoClaims() {
        UUID userId = createUser();
        AccountIdentity identity = new AccountIdentity(userId);
        String sessionId = UUID.randomUUID().toString();
        PostgresConversationStore conversationStore = bean(PostgresConversationStore.class);
        RunExecution firstRun = begin(identity, sessionId, new UserMessage("start"), null);
        WorkflowSnapshot initial = WorkflowSnapshot.start("test-workflow", 1, "plan", Map.of());
        WorkflowSnapshot binding = conversationStore.startWorkflow(identity, sessionId, firstRun.runId(), initial, 1, 1, 1, List.of());
        AssistantMessage batch = AssistantMessage.builder().toolCalls(List.of(
                new AssistantMessage.ToolCall("first", "function", "ask_user", "{}"),
                new AssistantMessage.ToolCall("second", "function", "ask_user", "{}"))).build();
        PendingQuestion firstQuestion = new PendingQuestion("first", "First?", List.of());
        PendingToolBatch firstPending = new PendingToolBatch(firstQuestion, List.of(), List.of("ask_user"), firstRun.runId(), 0);
        AgentState firstState = new AgentState(List.of(batch, new SystemMessage("hook note")));
        firstState.setAgentIteration(1);
        firstState.setPendingToolBatch(firstPending);
        WorkflowSnapshot firstWaiting = binding.withAgent("planner", firstState);
        conversationStore.finishWorkflow(identity, firstRun.runId(), binding, firstWaiting, new AgentState(List.of()), 5, 1, new AssistantMessage("First?"));

        RunExecution secondRun = begin(identity, sessionId, new UserMessage("one"), new QuestionReply("first", null));
        WorkflowSnapshot second = secondRun.workflow();
        assertEquals(2L, second.instanceVersion());
        PendingToolBatch claimedFirst = second.nodeState().getPendingToolBatch();
        assertEquals(firstRun.runId(), claimedFirst.originRunId());
        assertEquals(5, claimedFirst.originAssistantMessageSequence());
        assertFalse(second.nodeState().messages().get(0).getMetadata()
                .containsKey("runtime.toolOriginSequence"));
        ToolResultPart firstReceipt = ConversationTranscript.toolResult(batch.getToolCalls().get(0), "one");
        PendingQuestion secondQuestion = new PendingQuestion("second", "Second?", List.of());
        PendingToolBatch secondPending = new PendingToolBatch(secondQuestion, List.of(firstReceipt), List.of("ask_user"), firstRun.runId(), 5);
        AgentState secondState = new AgentState(List.of(batch));
        secondState.setAgentIteration(1);
        secondState.setPendingToolBatch(secondPending);
        WorkflowSnapshot secondWaiting = second.withAgent("planner", secondState);
        conversationStore.finishWorkflow(identity, secondRun.runId(), second, secondWaiting, new AgentState(List.of()), 2, 1, new AssistantMessage("Second?"));

        RunExecution thirdRun = begin(identity, sessionId, new UserMessage("two"), new QuestionReply("second", null));
        WorkflowSnapshot third = thirdRun.workflow();
        assertEquals(4L, third.instanceVersion());
        PendingToolBatch claimedSecond = third.nodeState().getPendingToolBatch();
        assertEquals(firstRun.runId(), claimedSecond.originRunId());
        assertEquals(5, claimedSecond.originAssistantMessageSequence());
        assertEquals("first", claimedSecond.completedReceipts().get(0).id());
        AssistantMessage original = (AssistantMessage) bean(HistoryMessagePersistenceService.class).messagesByRun(userId, sessionId)
                .get(firstRun.runId()).get(1);
        assertEquals(List.of("first", "second"), original.getToolCalls().stream().map(AssistantMessage.ToolCall::id).toList());
    }

    @Test void renamedServicesWireWithoutDuplicateBeans() {
        assertEquals(1, context.getBeansOfType(ConversationStore.class).size());
        assertEquals(1, context.getBeansOfType(GitChangeSetRepository.class).size());
        assertNotNull(bean(com.dataagent.tool.git.GitChangeSetService.class));
        assertSame(bean(GitChangeSetPersistenceService.class), context.getBean("gitChangeSetPersistenceService"));
    }

    @Test void memorySearchIsOwnedAndDistinct() {
        UUID a = createUser();
        UUID b = createUser();
        UserMemoryService memory = bean(UserMemoryService.class);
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
        UserMemoryService memory = bean(UserMemoryService.class);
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
        bean(UserAccountPersistenceService.class).removeById(a);
        assertDeleted("user_memory", "id", y.id());
        assertEquals(x.tags(), memory.listTags(b));
    }

    @Test void memoryToolsWriteDirectlyForTheBoundUser() {
        UUID owner = createUser();
        UUID other = createUser();
        UserMemoryService memory = bean(UserMemoryService.class);
        ToolContext invocation = new ToolContext(Map.of());
        MemoryUpsertTool upsert = bean(MemoryUpsertTool.class);
        MemoryDeleteTool delete = bean(MemoryDeleteTool.class);
        upsert.bind(owner);
        delete.bind(owner);
        MemoryWriteResponse created = upsert.execute(new MemoryUpsertArguments(null, "万元", List.of("金额")), invocation);
        assertEquals("created", created.status());
        UUID id = created.id();
        MemorySnapshot original = new MemorySnapshot(new MemoryItem(id, "万元", List.of("金额")), 1);
        assertEquals(original, memory.find(owner, id).orElseThrow());

        MemoryUpsertArguments edit = new MemoryUpsertArguments(id, "亿元", List.of("单位"));
        MemoryDeleteArguments removal = new MemoryDeleteArguments(id);
        MemoryUpsertTool otherUpsert = bean(MemoryUpsertTool.class);
        MemoryDeleteTool otherDelete = bean(MemoryDeleteTool.class);
        otherUpsert.bind(other);
        otherDelete.bind(other);
        assertEquals("记忆不存在", assertThrows(IllegalArgumentException.class,
                () -> otherUpsert.execute(edit, invocation)).getMessage());
        assertEquals("记忆不存在", assertThrows(IllegalArgumentException.class,
                () -> otherDelete.execute(removal, invocation)).getMessage());
        assertEquals(original, memory.find(owner, id).orElseThrow());
        assertTrue(memory.listTags(other).isEmpty());

        assertEquals(new MemoryWriteResponse("updated", id), upsert.execute(edit, invocation));
        assertEquals(new MemorySnapshot(new MemoryItem(id, "亿元", List.of("单位")), 2), memory.find(owner, id).orElseThrow());
        assertEquals(new MemoryWriteResponse("deleted", id), delete.execute(removal, invocation));
        assertTrue(memory.find(owner, id).isEmpty());
        assertDeleted("user_memory", "id", id);
    }

    private PendingToolBatch legacyCreate(AccountIdentity owner, String session) {
        MemoryItem item = new MemoryItem(UUID.randomUUID(), "万元", List.of("金额"));
        return legacyMemoryBatch(owner, session, "{\"content\":\"万元\",\"tags\":[\"金额\"]}",
                "confirmMemoryCreate", new MemoryChange("create", null, item));
    }

    /** 旧版写工具在变更落库前保存待确认的快照。 */
    private PendingToolBatch legacyMemoryBatch(AccountIdentity owner, String session, String input,
            String action, MemoryChange change) {
        PostgresConversationStore store = bean(PostgresConversationStore.class);
        String run = begin(owner, session, new UserMessage("记忆变更"), null).runId();
        String name = change.after() == null ? "memory_delete" : "memory_upsert";
        AssistantMessage.ToolCall call = new AssistantMessage.ToolCall("m", "function", name, input);
        AssistantMessage message = AssistantMessage.builder().toolCalls(List.of(call)).build();
        PendingQuestion question = new PendingQuestion("m", "确认变更记忆？", List.of(), "memory",
                List.of(action, "cancelMemory"), false, UUID.randomUUID().toString());
        PendingToolBatch pending = new PendingToolBatch(question, List.of(), List.of(name), run, 1, change);
        store.appendAssistant(owner, run, 1, 1, message);
        AgentState state = new AgentState(List.of(message));
        state.setPendingToolBatch(pending);
        store.finishCompleted(owner, run, 2, 1, state, new AssistantMessage(""));
        return pending;
    }

    private UserAnswer decision(PendingToolBatch batch, String action, String text) {
        return new UserAnswer(new QuestionReply("m", action, batch.pendingQuestion().confirmationId()), text,
                "2026-12-13T01:00:00Z");
    }

    @Test void memoryApprovalIsSingleUse() {
        AccountIdentity owner = new AccountIdentity(createUser());
        String session = UUID.randomUUID().toString();
        PostgresConversationStore store = bean(PostgresConversationStore.class);
        UserMemoryService memory = bean(UserMemoryService.class);
        PendingToolBatch batch = legacyCreate(owner, session);
        UUID id = batch.memoryChange().after().id();
        UserAnswer answer = decision(batch, "confirmMemoryCreate", "确认新增");
        UserMessage message = new UserMessage(answer.answerText());
        AccountIdentity other = new AccountIdentity(createUser());
        for (AccountIdentity actor : List.of(owner, other)) {
            assertThrows(StaleQuestionReplyException.class, () ->
                    begin(actor, UUID.randomUUID().toString(), message, answer.questionReply()));
        }
        assertThrows(StaleQuestionReplyException.class, () ->
                begin(owner, session, message, new QuestionReply("m", "confirmMemoryCreate", "old")));
        assertThrows(StaleQuestionReplyException.class, () -> begin(owner, session, message, null));
        RunExecution run = begin(owner, session, message, answer.questionReply());
        assertTrue(memory.find(owner.userId(), id).isEmpty());
        PendingToolBatch restored = run.chatState().getPendingToolBatch();
        ToolResultPart receipt = store.resolveMemory(owner, run.runId(), 1, 0, restored, answer);
        assertEquals("created", response(receipt).status());
        assertEquals(id, response(receipt).id());
        store.finishCompleted(owner, run.runId(), 2, 1, new AgentState(List.of()), new AssistantMessage("已保存"));
        assertThrows(StaleQuestionReplyException.class, () -> begin(owner, session, message, answer.questionReply()));
        store.clear(owner, session);
        assertTrue(memory.find(owner.userId(), id).isPresent());
    }

    private MemoryWriteResponse response(ToolResultPart receipt) {
        return JsonMapper.builder().build().readValue(receipt.toToolResponse().responseData(), MemoryWriteResponse.class);
    }

    @Test void memoryReceiptsReflectDecision() {
        AccountIdentity owner = new AccountIdentity(createUser());
        UserMemoryService memory = bean(UserMemoryService.class);
        MemoryItem original = new MemoryItem(UUID.randomUUID(), "万元", List.of("金额"));
        memory.insert(owner.userId(), original);
        String edit = """
                {"id":"%s","content":"亿元","tags":["单位"]}
                """.formatted(original.id());
        String delete = "{\"id\":\"" + original.id() + "\"}";
        String session = UUID.randomUUID().toString();
        String concurrent = UUID.randomUUID().toString();
        MemorySnapshot before = new MemorySnapshot(original, 1);
        MemoryItem edited = new MemoryItem(original.id(), "亿元", List.of("单位"));
        PendingToolBatch stale = legacyMemoryBatch(owner, concurrent, delete, "confirmMemoryDelete",
                new MemoryChange("delete", before, null));
        PendingToolBatch update = legacyMemoryBatch(owner, session, edit, "confirmMemoryUpdate",
                new MemoryChange("update", before, edited));
        ToolResultPart updated = resolve(owner, session, decision(update, "confirmMemoryUpdate", "确认修改"));
        assertEquals(update.memoryChange().after(), memory.find(owner.userId(), original.id()).orElseThrow().item());
        ToolResultPart conflict = resolve(owner, concurrent, decision(stale, "confirmMemoryDelete", "确认删除"));
        assertTrue(conflict.isError());
        assertEquals(original.id().toString(), conflict.attributes().get("memory.conflictId"));
        MemoryChange deletion = new MemoryChange("delete", new MemorySnapshot(edited, 2), null);
        PendingToolBatch cancel = legacyMemoryBatch(owner, session, delete, "confirmMemoryDelete", deletion);
        ToolResultPart cancelled = resolve(owner, session, decision(cancel, "cancelMemory", "取消"));
        assertEquals("true", cancelled.attributes().get(ConversationTranscript.TOOL_SKIPPED));
        assertEquals(2, memory.find(owner.userId(), original.id()).orElseThrow().version());
        PendingToolBatch removal = legacyMemoryBatch(owner, session, delete, "confirmMemoryDelete", deletion);
        ToolResultPart deleted = resolve(owner, session, decision(removal, "confirmMemoryDelete", "确认删除"));
        assertEquals(List.of("memory_upsert", "memory_delete", "memory_delete", "memory_delete"),
                List.of(updated, deleted, cancelled, conflict).stream().map(ToolResultPart::name).toList());
        assertEquals(List.of("updated", "deleted", "cancelled", "conflict"),
                List.of(updated, deleted, cancelled, conflict).stream().map(result -> response(result).status()).toList());
        assertTrue(memory.find(owner.userId(), original.id()).isEmpty());
    }

    /** 模拟工具事务成功后模型失败，确认跨 Run 的回执与变更已一起提交。 */
    private ToolResultPart resolve(AccountIdentity owner, String session, UserAnswer answer) {
        PostgresConversationStore store = bean(PostgresConversationStore.class);
        RunExecution run = begin(owner, session, new UserMessage(answer.answerText()), answer.questionReply());
        PendingToolBatch batch = run.chatState().getPendingToolBatch();
        ToolResultPart result = store.resolveMemory(owner, run.runId(), 1, 0, batch, answer);
        store.finishIncomplete(owner, run.runId(), ConversationRunStatus.FAILED, "模型失败", 2, 1, null);
        List<ToolResponseMessage> messages = bean(HistoryMessagePersistenceService.class).messagesByRun(owner.userId(), session)
                .get(run.runId()).stream().filter(ToolResponseMessage.class::isInstance).map(ToolResponseMessage.class::cast).toList();
        assertEquals(1, messages.size());
        assertEquals(1, messages.get(0).getMetadata().get(HistoryMessages.ASSISTANT_MESSAGE_SEQUENCE));
        ToolResultPart saved = messages.get(0).getResults().get(0);
        assertEquals(batch.originRunId(), saved.attributes().get(ConversationTranscript.TOOL_ORIGIN_RUN));
        assertEquals(response(result), response(saved));
        return result;
    }

    @Test void receiptFailureRollsBackMemory() {
        AccountIdentity owner = new AccountIdentity(createUser());
        String session = UUID.randomUUID().toString();
        PostgresConversationStore store = bean(PostgresConversationStore.class);
        PendingToolBatch batch = legacyCreate(owner, session);
        UserAnswer answer = decision(batch, "confirmMemoryCreate", "确认新增");
        String run = begin(owner, session, new UserMessage(answer.answerText()), answer.questionReply()).runId();
        store.appendAssistant(owner, run, 1, 0, new AssistantMessage("占用回执序号"));
        assertThrows(DataAccessException.class, () -> store.resolveMemory(owner, run, 1, 0, batch, answer));
        assertTrue(bean(UserMemoryService.class).find(owner.userId(), batch.memoryChange().after().id()).isEmpty());
        store.finishIncomplete(owner, run, ConversationRunStatus.FAILED, "失败", 2, 0, null);
        AgentState fallback = latestState(owner, session);
        assertNull(fallback.pendingQuestion());
        ToolResponseMessage receipt = (ToolResponseMessage) fallback.messages().get(1);
        assertEquals("执行结果未确认，不自动重试", receipt.getResults().get(0).toToolResponse().responseData());
    }

    @Test void legacyApprovalResumesOnceAndSearchesWithNewTool() {
        AccountIdentity owner = new AccountIdentity(createUser());
        String session = UUID.randomUUID().toString();
        PostgresConversationStore store = bean(PostgresConversationStore.class);
        String run = begin(owner, session, new UserMessage("记住金额单位"), null).runId();
        MemoryItem item = new MemoryItem(UUID.randomUUID(), "万元", List.of("金额"));
        PendingQuestion question = new PendingQuestion("m", "保存万元？", List.of(), "memory",
                List.of("confirmMemoryCreate", "cancelMemory"), false, "old-confirmation");
        AssistantMessage.ToolCall first = new AssistantMessage.ToolCall("first", "function", "memory",
                "{\"action\":\"search\",\"tags\":[\"金额\"]}");
        AssistantMessage batch = AssistantMessage.builder().toolCalls(List.of(first,
                new AssistantMessage.ToolCall("m", "function", "memory",
                        "{\"action\":\"upsert\",\"content\":\"万元\",\"tags\":[\"金额\"]}"),
                new AssistantMessage.ToolCall("last", "function", "memory", first.arguments()))).build();
        ToolResultPart prefix = ConversationTranscript.toolResult(first, "{\"items\":[]}");
        PendingToolBatch pending = new PendingToolBatch(question, List.of(prefix), List.of("memory"), run, 1,
                new MemoryChange("create", null, item));
        store.appendAssistant(owner, run, 1, 1, batch);
        store.appendToolResult(owner, run, 2, 1, 1, prefix, 0);
        AgentState saved = new AgentState(List.of(new SystemMessage("规则"), new UserMessage("记住金额单位"), batch));
        saved.setPendingToolBatch(pending);
        store.finishCompleted(owner, run, 3, 1, saved, new AssistantMessage(""));

        ModelInterceptor capture = (identity, state, tools, attributes, prompt, next) -> {
            ToolResponseMessage response = prompt.getInstructions().stream().filter(ToolResponseMessage.class::isInstance)
                    .map(ToolResponseMessage.class::cast).findFirst().orElseThrow();
            List<ToolResultPart> results = response.getResults();
            assertEquals(List.of("memory", "memory_upsert", "memory_search"), results.stream().map(ToolResultPart::name).toList());
            assertEquals("{\"items\":[]}", results.get(0).toToolResponse().responseData());
            assertEquals("created", response(results.get(1)).status());
            assertTrue(results.get(2).toToolResponse().responseData().contains(item.id().toString()));
            return Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("完成")))));
        };
        ChatRuntime runtime = memoryRuntime(store, capture);
        QuestionReply reply = new QuestionReply("m", "confirmMemoryCreate", "old-confirmation");
        runMemoryChat(runtime, owner, session, "确认新增", reply);
        assertEquals(List.of(item), bean(UserMemoryService.class).search(owner.userId(), item.tags()));
        assertNull(latestState(owner, session).pendingQuestion());
        assertEquals("完成", latestState(owner, session).messages().get(4).getText());
        assertThrows(StaleQuestionReplyException.class, () -> begin(owner, session, new UserMessage("确认新增"), reply));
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
        PostgresConversationStore store = bean(PostgresConversationStore.class);
        UserMemoryService memory = bean(UserMemoryService.class);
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
        PendingToolBatch first = latestState(owner, session).getPendingToolBatch();
        assertEquals("ask_user", first.questionToolName());
        assertNull(first.memoryChange());
        assertNull(first.pendingQuestion().confirmationId());
        assertTrue(memory.listTags(owner.userId()).isEmpty());
        QuestionReply firstReply = new QuestionReply("ask1", null);
        runMemoryChat(runtime, owner, session, "取消", firstReply);
        assertNull(latestState(owner, session).pendingQuestion());
        assertTrue(memory.listTags(owner.userId()).isEmpty());

        runMemoryChat(runtime, owner, session, "重新申请", null);
        PendingToolBatch second = latestState(owner, session).getPendingToolBatch();
        assertEquals("ask2", second.pendingQuestion().toolCallId());
        assertNull(second.memoryChange());
        assertTrue(memory.listTags(owner.userId()).isEmpty());
        assertThrows(StaleQuestionReplyException.class, () -> begin(owner, session, new UserMessage("确认新增"), firstReply));
        runMemoryChat(runtime, owner, session, "确认新增", new QuestionReply("ask2", null));
        AgentState saved = latestState(owner, session);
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

    @Test void streamRunsOnlyAfterSuccessfulAdmission() {
        AccountService accounts = bean(AccountService.class);
        AccountIdentity owner = new AccountIdentity(accounts.register("test-" + UUID.randomUUID(), "local-test").userId());
        String session = UUID.randomUUID().toString();
        String other = UUID.randomUUID().toString();
        PostgresConversationStore store = bean(PostgresConversationStore.class);
        ChatRunPersistenceService runs = bean(ChatRunPersistenceService.class);
        AtomicInteger calls = new AtomicInteger();
        ChatRuntime runtime = memoryRuntime(store, (identity, state, tools, attributes, prompt, next) -> {
            assertTrue(runs.hasActive(owner.userId(), session));
            calls.incrementAndGet();
            return Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("完成")))));
        });
        ChatService service = new ChatService(bean(ChatProperties.class), store, accounts, runtime, bean(TransactionTemplate.class));

        List<AgentEvent> events = service.stream(owner, new ChatRequest(session, "开始"))
                .collectList().block(Duration.ofSeconds(10));
        assertEquals(AgentEventType.STARTED, events.get(0).getEventType());
        assertEquals(AgentEventType.COMPLETED, events.get(events.size() - 1).getEventType());
        assertFalse(runs.hasActive(owner.userId(), session));
        assertThrows(StaleQuestionReplyException.class, () ->
                service.stream(owner, new ChatRequest(other, "继续", new QuestionReply("old", null))));
        assertTrue(store.snapshot(owner, other).isEmpty());
        assertEquals(1, calls.get());
    }

    private AssistantMessage toolCall(String id, String name, String arguments) {
        return AssistantMessage.builder().toolCalls(List.of(new AssistantMessage.ToolCall(id, "function", name, arguments))).build();
    }

    private WorkflowSnapshot runDbt(ChatRuntime runtime, AccountIdentity owner, String session, String input,
            QuestionReply reply, AtomicInteger edits) {
        PostgresConversationStore store = bean(PostgresConversationStore.class);
        AccountToolContext account = new AccountToolContext(owner.userId(), "repo", "token", 1L, null);
        RunExecution run = new RunExecution(owner, session, UUID.randomUUID().toString(),
                Map.of(AccountToolContext.TOOL_CONTEXT_KEY, account, AgentTool.SESSION_ID, session), event -> {
                    if (event.getEventType() == AgentEventType.TOOL_STARTED
                            && "git_edit".equals(event.getToolCall().getToolName())) {
                        edits.incrementAndGet();
                    }
                }, store);
        store.begin(run, new UserMessage(input), reply);
        WorkflowSnapshot claimed = run.workflow();
        runtime.run(run, input, reply);
        return claimed;
    }

    @Test void draftPausesOnConflictingKnowledgeAndKeepsDecisionAcrossRevisions() {
        AccountIdentity owner = new AccountIdentity(createUser());
        String session = UUID.randomUUID().toString();
        WorkflowInstanceStore workflows = bean(WorkflowInstanceStore.class);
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
                        bean(GitEditTool.class), bean(GitCommitTool.class), bean(GitDiscardTool.class),
                        bean(MemoryUpsertTool.class), bean(MemoryDeleteTool.class)));
        ChatRuntime runtime = new ChatRuntime(Optional.of(agent), new WorkflowRunner(bean(PostgresConversationStore.class),
                List.of(bean(DbtModelingWorkflow.class).build(agent))));

        runDbt(runtime, owner, session, "新增 GMV", null, edits);
        WorkflowSnapshot waiting = workflows.waiting(owner.userId(), session).orElseThrow();
        assertEquals("draft", waiting.nodeId());
        assertEquals("developer", waiting.activeAgentName());
        assertEquals("metric", waiting.pendingQuestion().toolCallId());
        assertEquals(0, edits.get());
        assertEquals(5, instructions.size());
        assertTrue(instructions.get(3).contains("财务指标规范"));
        assertTrue(receipts.stream().anyMatch(result -> result.contains("运营指标规范")));
        assertTrue(toolNames.get(3).containsAll(Set.of("ask_user", "search_knowledge", "git_edit")));
        for (String tool : List.of("git_commit", "git_discard", "memory_upsert", "memory_delete")) {
            assertFalse(toolNames.get(3).contains(tool), tool);
        }

        WorkflowSnapshot claimed = runDbt(runtime, owner, session, "扣除退款", new QuestionReply("metric", null), edits);
        assertEquals(waiting.nodeVisitId(), claimed.nodeVisitId());
        assertTrue(receipts.contains("扣除退款"));
        WorkflowSnapshot review = workflows.waiting(owner.userId(), session).orElseThrow();
        assertEquals("review", review.nodeId());
        assertEquals(decision, review.businessData().get("draftSummary"));
        runDbt(runtime, owner, session, "补注释", new QuestionReply(review.pendingQuestion().toolCallId(), "revise"), edits);
        assertTrue(instructions.get(6).contains(decision));
        WorkflowSnapshot revised = workflows.waiting(owner.userId(), session).orElseThrow();
        runDbt(runtime, owner, session, "改为包含退款",
                new QuestionReply(revised.pendingQuestion().toolCallId(), "changeSpec"), edits);
        assertTrue(instructions.get(7).contains(decision));
        assertTrue(instructions.get(7).contains("改为包含退款"));
        assertTrue(instructions.get(8).contains("改为包含退款"));
        assertTrue(instructions.get(9).contains("按新需求包含退款"));
        for (int node : List.of(1, 2, 3)) {
            assertTrue(instructions.get(node).contains("立即单独调用 ask_user"));
            assertTrue(instructions.get(node).contains("出处"));
        }
        runDbt(runtime, owner, UUID.randomUUID().toString(), "新增 GMV", null, edits);
        assertFalse(instructions.get(11).contains("包含退款"));
        assertFalse(instructions.get(11).contains(decision));
    }

    private ChatRuntime memoryRuntime(PostgresConversationStore store, ModelInterceptor capture) {
        ReactAgent agent = new ReactAgent("chat", "规则",
                new ModelStreamCaller(prompt -> fail("不应访问外部模型"), List.of(capture)),
                bean(AgentHooks.class), bean(ToolExecutor.class), () -> Stream.of(
                        bean(MemorySearchTool.class), bean(MemoryUpsertTool.class), bean(MemoryDeleteTool.class), bean(AskUserTool.class)));
        return new ChatRuntime(Optional.of(agent), new WorkflowRunner(store, List.of()));
    }

    private void runMemoryChat(ChatRuntime runtime, AccountIdentity owner, String session, String text, QuestionReply reply) {
        RunExecution run = begin(owner, session, new UserMessage(text), reply);
        runtime.run(run, text, reply);
    }

    private RunExecution begin(AccountIdentity owner, String session, UserMessage question, QuestionReply reply) {
        PostgresConversationStore store = bean(PostgresConversationStore.class);
        RunExecution run = new RunExecution(owner, session, UUID.randomUUID().toString(), Map.of(), event -> {}, store);
        store.begin(run, question, reply);
        return run;
    }

    private AgentState latestState(AccountIdentity owner, String session) {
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
        jdbc.update("insert into knowledge_documents(id,user_id,knowledge_base_id,title,content,content_hash,index_status)"
                + " values (?,?,?,'标题','正文','hash','INDEXED')", id, user, kb);
        bean(KnowledgeDocumentPersistenceService.class).insertSource(new KnowledgeDocumentSourceEntity(
                id, kb, "FEISHU", externalId, "https://test.feishu.cn/docx/" + externalId, null));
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
            assertTrue(docs.lockSource(busy, false).isPresent());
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
                select d.xmin::text doc, s.xmin::text source, b.xmin::text base, d.content_hash hash
                from knowledge_documents d join knowledge_document_sources s on s.document_id=d.id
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
        assertEquals(before.get("doc"), versions(doc.id()).get("doc"));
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
        assertTrue(docs.lockSource(new KnowledgeSyncTarget(createUser(), kb, target.documentId()), false).isEmpty());
        assertTrue(docs.lockSource(new KnowledgeSyncTarget(owner, UUID.randomUUID(), target.documentId()), false).isEmpty());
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
            assertTrue(documents.lockSource(target, false).isEmpty());
            status.setRollbackOnly();
        });
        assertTrue(documents.lockSource(target, false).isPresent());
        assertTrue(bases.softDelete(kb, owner));
        assertEquals(0, jdbc.queryForObject("select count(*) from knowledge_document_sources where knowledge_base_id=?", Integer.class, kb));
        assertEquals(List.of(otherTarget), documents.listSyncTargets().stream()
                .filter(t -> t.userId().equals(owner) || t.userId().equals(other)).toList());
        jdbc.update("update user_account set is_deleted=true where user_id=?", other);
        assertFalse(documents.listSyncTargets().contains(otherTarget));
    }

    @Test void lockedSourceIsNotResurrected() throws Exception {
        UUID user = createUser();
        UUID kb = createKnowledgeBase(user);
        KnowledgeSyncTarget target = createBoundDocument(user, kb, "docA");
        KnowledgeDocumentPersistenceService documents = bean(KnowledgeDocumentPersistenceService.class);
        CompletableFuture<Boolean> deletion = bean(TransactionTemplate.class).execute(status -> {
            assertTrue(documents.lockSource(target, false).isPresent());
            CompletableFuture.runAsync(() -> assertThrows(DataAccessException.class,
                    () -> documents.lockSource(target, true))).orTimeout(3, TimeUnit.SECONDS).join();
            return CompletableFuture.supplyAsync(() -> documents.softDelete(target.documentId(), kb, user));
        });
        assertTrue(deletion.get(3, TimeUnit.SECONDS));
        assertTrue(documents.lockSource(target, false).isEmpty());
        assertNotEquals(target.documentId(), createBoundDocument(user, kb, "docA").documentId());
    }

    private static <T> T bean(Class<T> type) { return context.getBean(type); }
    private static UUID createUser() {
        UUID userId = UUID.randomUUID();
        bean(UserAccountPersistenceService.class).save(new UserAccountEntity(userId, "test-" + userId, "test-hash"));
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
