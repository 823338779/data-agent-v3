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
