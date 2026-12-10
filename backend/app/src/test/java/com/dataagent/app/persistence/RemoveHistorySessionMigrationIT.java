package com.dataagent.app.persistence;

import com.dataagent.model.persistence.CheckpointState;

import com.dataagent.app.PostgresSaver;
import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.persistence.ConversationSummary;
import com.dataagent.model.persistence.RunStartContext;
import com.dataagent.runtime.persistence.Saver;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.context.ConfigurableApplicationContext;

import java.util.List;
import java.util.Map;

import static com.dataagent.app.persistence.PostgresTestDatabase.ADMIN;
import static com.dataagent.app.persistence.PostgresTestDatabase.TEST_HASH;
import static org.assertj.core.api.Assertions.assertThat;

class RemoveHistorySessionMigrationIT {
    @RegisterExtension
    final PostgresTestDatabase database = new PostgresTestDatabase();

    @Test
    void upgradesVersion15WithoutRewritingMessages() {
        Flyway.configure().dataSource(database.dataSource()).target("15")
                .placeholders(Map.of("bootstrapAdminPasswordHash", TEST_HASH)).load().migrate();
        try (TestMybatisClient client = new TestMybatisClient(database.dataSource())) {
            TestSqlMapper sql = client.sql();
            sql.insertLegacySession(ADMIN, "legacy", "旧标题");
            sql.insertVersion15AiSession(ADMIN, "legacy");
            sql.insertLegacyRun(ADMIN, "legacy-run", "legacy", "COMPLETED");
            sql.insertVersion15Events(ADMIN);
            List<Map<String, Object>> history = sql.selectMaps("SELECT * FROM ai_session_event WHERE session_id='legacy' ORDER BY seq");

            try (ConfigurableApplicationContext app = database.startApp()) {
                String historySql = "SELECT * FROM chat_message WHERE session_id='legacy' ORDER BY seq";
                assertThat(sql.isRelationMissing("public.ai_session")).isTrue();
                List<Map<String, Object>> migrated = sql.selectMaps(historySql);
                assertThat(migrated).hasSameSizeAs(history);
                for (int i = 0; i < history.size(); i++) {
                    assertThat(migrated.get(i)).containsAllEntriesOf(history.get(i)).containsEntry("is_deleted", false);
                }
                Saver saver = app.getBean(PostgresSaver.class);
                AccountIdentity owner = new AccountIdentity(ADMIN);
                assertThat(saver.snapshot(owner, "legacy").orElseThrow().getRuns().get(0).getMessages())
                        .extracting(message -> message.getText()).containsExactly("旧问题", "旧回答");
                saver.rename(owner, "legacy", "新标题");
                assertThat(saver.recent(owner)).extracting(ConversationSummary::getTitle).containsExactly("新标题");
                verifyContinuation(saver, owner);
                saver.clear(owner, "legacy");
                assertThat(sql.selectMaps(historySql)).hasSize(4).allSatisfy(row -> {
                    assertThat(row).containsEntry("is_deleted", true);
                    assertThat(row.get("deleted_at")).isNotNull();
                });
            }
        }
    }

    private static void verifyContinuation(Saver saver, AccountIdentity owner) {
        RunStartContext run = saver.begin(owner, "legacy", new UserMessage("继续"), null);
        assertThat(run.isCheckpointRestored()).isFalse();
        saver.finishCompleted(owner, run.getRunId(), 1, 1, CheckpointState.empty(), new AssistantMessage("续答"));
        assertThat(saver.snapshot(owner, "legacy").orElseThrow().getRuns().get(1).getMessages())
                .extracting(message -> message.getText()).containsExactly("继续", "续答");
    }

    @Test
    void freshDatabaseWritesHistoryWithOnlyTheBusinessSession() {
        try (ConfigurableApplicationContext app = database.startApp()) {
            assertThat(app.getBean(TestSqlMapper.class).isRelationMissing("public.ai_session")).isTrue();
            Saver saver = app.getBean(PostgresSaver.class);
            AccountIdentity owner = new AccountIdentity(ADMIN);
            saver.begin(owner, "fresh", new UserMessage("新会话"), null);
            assertThat(saver.snapshot(owner, "fresh").orElseThrow().getRuns().get(0).getMessages())
                    .extracting(message -> message.getText()).containsExactly("新会话");
        }
    }
}
