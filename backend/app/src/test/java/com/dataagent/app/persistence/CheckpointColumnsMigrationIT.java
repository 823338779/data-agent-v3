package com.dataagent.app.persistence;

import java.util.List;
import java.util.Map;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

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
        try (TestMybatisClient client = new TestMybatisClient(database.dataSource())) {
            TestSqlMapper sql = client.sql();
            sql.insertLegacySession(ADMIN, "saved", "对话");
            for (String runId : List.of("ordinary", "early", "invite", "closed")) {
                sql.insertLegacyRun(ADMIN, runId, "saved", "COMPLETED");
            }
            String batch = """
                    [{"role":"ASSISTANT","metadata":{},"parts":[{"type":"text","text":"已核对","attributes":{}},
                      {"type":"tool_call","name":"ask_user","id":"Q","callType":"function","arguments":"{}","attributes":{}}]}]
                    """;
            String question = """
                    {"interruptionId":"I","toolCallId":"Q","question":"需要哪周？","options":["上周"]}
                    """;
            sql.insertVersion20Checkpoints(ADMIN, batch, question);

            Flyway.configure().dataSource(database.dataSource())
                    .placeholders(Map.of("bootstrapAdminPasswordHash", TEST_HASH)).load().migrate();
            assertThat(sql.selectRunsWithMatchingCheckpoint(question, batch))
                    .containsExactlyInAnyOrder("ordinary", "early");
            assertThat(sql.selectStrings("SELECT run_id FROM chat_checkpoint WHERE pending_question IS NULL"))
                    .containsExactlyInAnyOrder("invite", "closed");
            assertThat(sql.selectString("""
                    SELECT model_messages #>> '{0,parts,0,text}' FROM chat_checkpoint
                    WHERE run_id='invite' AND jsonb_array_length(model_messages #> '{0,parts}')=1
                    """)).isEqualTo("已核对\n需要哪周？");
            assertThat(sql.selectInteger("SELECT count(*) FROM chat_checkpoint WHERE business_data->>'report'='月报'"))
                    .isEqualTo(4);
        }
    }

    @Test
    void refusesToDiscardExistingCheckpoints() {
        Flyway.configure().dataSource(database.dataSource()).target("16")
                .placeholders(Map.of("bootstrapAdminPasswordHash", TEST_HASH)).load().migrate();
        try (TestMybatisClient client = new TestMybatisClient(database.dataSource())) {
            TestSqlMapper sql = client.sql();
            sql.insertLegacySession(ADMIN, "saved", "对话");
            sql.insertLegacyRun(ADMIN, "saved-run", "saved", "COMPLETED");
            sql.insertVersion16Checkpoint(ADMIN);

            assertThatThrownBy(() -> Flyway.configure().dataSource(database.dataSource())
                    .placeholders(Map.of("bootstrapAdminPasswordHash", TEST_HASH)).load().migrate())
                    .isInstanceOf(FlywayException.class).hasStackTraceContaining("23502");
            assertThat(sql.selectString("""
                    SELECT state_data #>> '{businessData,report}' FROM chat_checkpoint WHERE session_id='saved'
                    """)).isEqualTo("月报");
            assertThat(sql.selectTableColumns("chat_checkpoint"))
                    .doesNotContain("model_messages", "workflow_state", "business_data");
        }
    }
}
