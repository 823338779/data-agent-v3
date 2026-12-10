package com.dataagent.app.persistence;

import com.dataagent.app.AgentApplication;
import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.PendingToolBatch;
import com.dataagent.model.git.GitChangeSet;
import com.dataagent.model.git.GitChangeSetRepository;
import com.dataagent.model.memory.MemoryStore;
import com.dataagent.model.persistence.CheckpointState;
import com.dataagent.model.workflow.WorkflowBinding;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.persistence.entity.*;
import com.dataagent.persistence.service.*;
import com.dataagent.runtime.persistence.ConversationStore;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.ai.chat.messages.AssistantMessage;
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
        CheckpointState state = new CheckpointState(new CheckpointState.AgentExecutionState(List.of(message), pending),
                Map.of("node", "plan"));
        bean(ChatCheckpointPersistenceService.class).put(userId, sessionId, runId, state);
        CheckpointState restored = bean(ChatCheckpointPersistenceService.class).getLatest(userId, sessionId).orElseThrow().state();
        assertEquals(3, restored.executionState().pendingToolBatch().originAssistantMessageSequence());
        assertEquals("plan", restored.businessData().get("node"));
        assertTrue(jdbc.queryForObject("SELECT pending_question::text FROM chat_checkpoint WHERE run_id=?", String.class, runId)
                .contains("originAssistantSequence"));

        WorkflowSnapshot snapshot = WorkflowSnapshot.start("test-workflow", 1, "plan", Map.of("spec", "model"));
        WorkflowBinding binding = bean(WorkflowInstanceStore.class).start(new AccountIdentity(userId), sessionId, runId, snapshot);
        WorkflowInstanceEntity workflow = bean(WorkflowInstanceStore.class).getById(binding.workflowInstanceId());
        assertEquals("test-workflow", workflow.getWorkflowName());
        assertEquals("RUNNING", workflow.getWorkflowStatus());
        assertTrue(workflow.getWorkflowSnapshotJson().contains("plan"));

        bean(HistoryMessagePersistenceService.class).append(userId, sessionId, runId, new UserMessage("hello"));
        assertEquals("hello", bean(HistoryMessagePersistenceService.class).messagesByRun(userId, sessionId).get(runId).get(0).getText());

        GitChangeSet draft = new GitChangeSet();
        draft.setChangeSetId(UUID.randomUUID().toString());
        draft.setSessionId(sessionId);
        draft.setRepositoryName("owner/repo");
        draft.setBranchName("main");
        draft.setBaseCommitSha("base-commit");
        draft.getFileChangesByPath().put("model.sql", new GitChangeSet.FileChange(null, null, "select 1"));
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

    @Test void memoryKeyEncodingIsStable() {
        UUID firstUser = createUser(), secondUser = createUser();
        List<String> namespace = List.of("users", "local-user", "memories");
        MemoryStore store = bean(MemoryStore.class);
        store.put(firstUser, namespace, "preferences", Map.of("language", "zh"));
        store.put(firstUser, namespace, "preferences", Map.of("language", "en"));
        store.put(secondUser, namespace, "preferences", Map.of("language", "ja"));
        assertEquals(Map.of("language", "en"), store.findValue(firstUser, namespace, "preferences").orElseThrow());
        assertEquals(Map.of("language", "ja"), store.findValue(secondUser, namespace, "preferences").orElseThrow());
        Map<String, Object> row = jdbc.queryForMap("SELECT id, id_hash FROM agent_memory WHERE user_id=?", firstUser);
        assertEquals("eyJuYW1lc3BhY2UiOlsidXNlcnMiLCJsb2NhbC11c2VyIiwibWVtb3JpZXMiXSwia2V5IjoicHJlZmVyZW5jZXMifQ==", row.get("id"));
        assertEquals("80c44c5337e348365f1b058ff0e3a7448ed592d38023196937c95a3d99c18d31", row.get("id_hash"));
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM agent_memory WHERE user_id=?", Integer.class, firstUser));
    }

    @Test void renamedServicesWireWithoutDuplicateBeans() {
        assertEquals(1, context.getBeansOfType(ConversationStore.class).size());
        assertEquals(1, context.getBeansOfType(GitChangeSetRepository.class).size());
        assertEquals(1, context.getBeansOfType(MemoryStore.class).size());
        assertNotNull(bean(com.dataagent.tool.git.GitChangeSetService.class));
        assertSame(bean(GitChangeSetPersistenceService.class), context.getBean("gitChangeSetPersistenceService"));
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
