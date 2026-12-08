package com.dataagent.app.persistence;

import java.util.Map;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.jdbc.core.JdbcTemplate;

import static com.dataagent.app.persistence.PostgresTestDatabase.ADMIN;
import static com.dataagent.app.persistence.PostgresTestDatabase.TEST_HASH;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CheckpointColumnsMigrationIT {
    @RegisterExtension
    final PostgresTestDatabase database = new PostgresTestDatabase();

    @Test
    void migratesPendingChatQuestionsAndKeepsConversationHistory() {
        Flyway.configure().dataSource(database.dataSource()).target("20")
                .placeholders(Map.of("bootstrapAdminPasswordHash", TEST_HASH)).load().migrate();
        JdbcTemplate jdbc = new JdbcTemplate(database.dataSource());
        jdbc.update("INSERT INTO chat_session(user_id,session_id,title) VALUES (?, 'saved', '对话')", ADMIN);
        jdbc.update("""
                INSERT INTO chat_run(user_id,run_id,session_id,status)
                SELECT ?, id, 'saved', 'COMPLETED' FROM (VALUES ('ordinary'), ('early'), ('invite'), ('closed')) runs(id)
                """, ADMIN);
        String batch = """
                [{"role":"ASSISTANT","metadata":{},"parts":[{"type":"text","text":"已核对","attributes":{}},
                  {"type":"tool_call","name":"ask_user","id":"Q","callType":"function","arguments":"{}","attributes":{}}]}]
                """;
        String question = """
                {"interruptionId":"I","toolCallId":"Q","question":"需要哪周？","options":["上周"]}
                """;
        jdbc.update("""
                INSERT INTO chat_checkpoint(user_id,session_id,run_id,model_messages,workflow_state,business_data)
                SELECT ?, 'saved', id, messages, state, '{"report":"月报"}' FROM (VALUES
                    ('ordinary', ?::jsonb, jsonb_build_object('chatPending', ?::jsonb || '{"workflowInvitation":false}'::jsonb)),
                    ('early', '[]', jsonb_build_object('nextNode', '__chat_ask_user__', 'pendingQuestion', ?::jsonb,
                        'child', jsonb_build_object('messages', ?::jsonb, 'interruption', '{"toolName":"ask_user"}'::jsonb))),
                    ('invite', ?::jsonb, jsonb_build_object('chatPending', ?::jsonb || '{"workflowInvitation":true}'::jsonb)),
                    ('closed', '[]', '{"nextNode":"analyze","pendingQuestion":{"toolCallId":"Q"}}')
                ) checkpoints(id, messages, state)
                """, ADMIN, batch, question, question, batch, batch, question);

        Flyway.configure().dataSource(database.dataSource())
                .placeholders(Map.of("bootstrapAdminPasswordHash", TEST_HASH)).load().migrate();
        assertThat(jdbc.queryForList("""
                SELECT run_id FROM chat_checkpoint WHERE pending_question = ?::jsonb AND model_messages = ?::jsonb
                """, String.class, question, batch)).containsExactlyInAnyOrder("ordinary", "early");
        assertThat(jdbc.queryForList("SELECT run_id FROM chat_checkpoint WHERE pending_question IS NULL", String.class))
                .containsExactlyInAnyOrder("invite", "closed");
        assertThat(jdbc.queryForObject("""
                SELECT model_messages #>> '{0,parts,0,text}' FROM chat_checkpoint
                WHERE run_id='invite' AND jsonb_array_length(model_messages #> '{0,parts}')=1
                """, String.class)).isEqualTo("已核对\n需要哪周？");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM chat_checkpoint WHERE business_data->>'report'='月报'", Integer.class))
                .isEqualTo(4);
    }

    @Test
    void refusesToDiscardExistingCheckpoints() {
        Flyway.configure().dataSource(database.dataSource()).target("16")
                .placeholders(Map.of("bootstrapAdminPasswordHash", TEST_HASH)).load().migrate();
        JdbcTemplate jdbc = new JdbcTemplate(database.dataSource());
        jdbc.update("INSERT INTO chat_session(user_id,session_id,title) VALUES (?, 'saved', '对话')", ADMIN);
        jdbc.update("""
                INSERT INTO chat_run(user_id,run_id,session_id,status)
                VALUES (?, 'saved-run', 'saved', 'COMPLETED')
                """, ADMIN);
        jdbc.update("""
                INSERT INTO chat_checkpoint(user_id,session_id,run_id,state_data)
                VALUES (?, 'saved', 'saved-run',
                    '{"version":2,"system":{"messages":[],"workflow":{}},"businessData":{"report":"月报"}}')
                """, ADMIN);

        assertThatThrownBy(() -> Flyway.configure().dataSource(database.dataSource())
                .placeholders(Map.of("bootstrapAdminPasswordHash", TEST_HASH)).load().migrate())
                .isInstanceOf(FlywayException.class).hasStackTraceContaining("23502");
        assertThat(jdbc.queryForObject("""
                SELECT state_data #>> '{businessData,report}' FROM chat_checkpoint WHERE session_id='saved'
                """, String.class)).isEqualTo("月报");
        assertThat(jdbc.queryForList("""
                SELECT column_name FROM information_schema.columns WHERE table_name='chat_checkpoint'
                """, String.class)).doesNotContain("model_messages", "workflow_state", "business_data");
    }
}
