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
import org.springframework.jdbc.core.JdbcTemplate;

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
        JdbcTemplate jdbc = new JdbcTemplate(database.dataSource());
        jdbc.update("INSERT INTO chat_session(user_id,session_id,title) VALUES (?, 'legacy', '旧标题')", ADMIN);
        jdbc.update("""
                INSERT INTO ai_session(user_id,id,created_at,metadata,event_version)
                VALUES (?, 'legacy', CURRENT_TIMESTAMP, '{}', 2)
                """, ADMIN);
        jdbc.update("""
                INSERT INTO chat_run(user_id,run_id,session_id,status)
                VALUES (?, 'legacy-run', 'legacy', 'COMPLETED')
                """, ADMIN);
        jdbc.update("""
                INSERT INTO ai_session_event
                    (user_id,id,session_id,"timestamp",message_type,message_content,payload,metadata)
                VALUES
                    (?, 'q', 'legacy', CURRENT_TIMESTAMP, 'USER', '旧问题',
                        '{"parts":[{"type":"text","text":"旧问题","attributes":{}}],"metadata":{"messageType":"USER"},"payload":{}}',
                        '{"runId":"legacy-run"}'),
                    (?, 'a', 'legacy', CURRENT_TIMESTAMP, 'ASSISTANT', '旧回答',
                        '{"parts":[{"type":"text","text":"旧回答","attributes":{}}],"metadata":{"messageType":"ASSISTANT","messageSequence":1,"modelIteration":1},"payload":{}}',
                        '{"runId":"legacy-run"}')
                """, ADMIN, ADMIN);
        List<Map<String, Object>> history = jdbc.queryForList("SELECT * FROM ai_session_event WHERE session_id='legacy' ORDER BY seq");

        try (ConfigurableApplicationContext app = database.startApp()) {
            String historySql = "SELECT * FROM chat_message WHERE session_id='legacy' ORDER BY seq";
            assertThat(jdbc.queryForObject("SELECT to_regclass('public.ai_session') IS NULL", Boolean.class)).isTrue();
            List<Map<String, Object>> migrated = jdbc.queryForList(historySql);
            assertThat(migrated).hasSameSizeAs(history);
            for (int i = 0; i < history.size(); i++) {
                assertThat(migrated.get(i)).containsAllEntriesOf(history.get(i)).containsEntry("is_deleted", false);
            }
            Saver saver = app.getBean(PostgresSaver.class);
            AccountIdentity owner = new AccountIdentity(ADMIN);
            assertThat(saver.snapshot(owner, "legacy", true).orElseThrow().getRuns().get(0).getMessages())
                    .extracting(message -> message.getText()).containsExactly("旧问题", "旧回答");
            saver.rename(owner, "legacy", "新标题");
            assertThat(saver.recent(owner)).extracting(ConversationSummary::getTitle).containsExactly("新标题");
            verifyContinuation(saver, owner);
            saver.clear(owner, "legacy");
            assertThat(jdbc.queryForList(historySql)).hasSize(4).allSatisfy(row -> {
                assertThat(row).containsEntry("is_deleted", true);
                assertThat(row.get("deleted_at")).isNotNull();
            });
        }
    }

    private static void verifyContinuation(Saver saver, AccountIdentity owner) {
        RunStartContext run = saver.begin(owner, "legacy", new UserMessage("继续"), null, true);
        assertThat(run.isCheckpointRestored()).isFalse();
        saver.finishCompleted(owner, run.getRunId(), 1, 1, CheckpointState.empty(), new AssistantMessage("续答"));
        assertThat(saver.snapshot(owner, "legacy", true).orElseThrow().getRuns().get(1).getMessages())
                .extracting(message -> message.getText()).containsExactly("继续", "续答");
    }

    @Test
    void freshDatabaseWritesHistoryWithOnlyTheBusinessSession() {
        try (ConfigurableApplicationContext app = database.startApp()) {
            JdbcTemplate jdbc = new JdbcTemplate(database.dataSource());
            assertThat(jdbc.queryForObject("SELECT to_regclass('public.ai_session') IS NULL", Boolean.class)).isTrue();
            Saver saver = app.getBean(PostgresSaver.class);
            AccountIdentity owner = new AccountIdentity(ADMIN);
            saver.begin(owner, "fresh", new UserMessage("新会话"), null, true);
            assertThat(saver.snapshot(owner, "fresh", true).orElseThrow().getRuns().get(0).getMessages())
                    .extracting(message -> message.getText()).containsExactly("新会话");
        }
    }
}
