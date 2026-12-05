package com.metricplatform.runtimeimpl.persistence;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MultiAccountMigrationIT {
    static final UUID ADMIN = UUID.fromString("00000000-0000-0000-0000-000000000001");
    static final String TEST_HASH = "$2a$12$abcdefghijklmnopqrstuuP0xDwGQNGXK9BeQKhkn9X8REjG0fPKK";
    static final List<String> TABLES = List.of("chat_session", "chat_run", "chat_message", "ai_session",
            "ai_session_index", "ai_session_event", "chat_checkpoint", "git_change_set", "git_file_change", "agent_memory");

    @ParameterizedTest
    @ValueSource(strings = {"", "plaintext-password", "$2a$12$invalid"})
    void refusesMissingOrMalformedBootstrapHashBeforeTakingOwnership(String passwordHash) {
        try (PostgreSQLContainer db = new PostgreSQLContainer("postgres:16-alpine")) {
            db.start();
            DriverManagerDataSource source = new DriverManagerDataSource(db.getJdbcUrl(), db.getUsername(), db.getPassword());
            Flyway.configure().dataSource(source).target("12").load().migrate();
            JdbcTemplate jdbc = new JdbcTemplate(source);
            jdbc.update("INSERT INTO chat_session(session_id,title) VALUES ('legacy','旧标题')");
            assertThatThrownBy(() -> Flyway.configure().dataSource(source)
                    .placeholders(Map.of("bootstrapAdminPasswordHash", passwordHash)).load().migrate())
                    .hasStackTraceContaining("bootstrapAdminPasswordHash 必须提供有效的 BCrypt 哈希");
            assertThat(jdbc.queryForObject("SELECT to_regclass('user_account') IS NULL", Boolean.class)).isTrue();
            assertThat(jdbc.queryForObject("SELECT title FROM chat_session", String.class)).isEqualTo("旧标题");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM information_schema.columns WHERE table_name='chat_session' AND column_name='user_id'", Integer.class)).isZero();
        }
    }

    @Test
    void migratesEveryLegacyRowToAdminWithoutResettingCredentialsOrChangingData() {
        try (PostgreSQLContainer db = new PostgreSQLContainer("postgres:16-alpine")) {
            db.start();
            DriverManagerDataSource source = new DriverManagerDataSource(db.getJdbcUrl(), db.getUsername(), db.getPassword());
            Flyway.configure().dataSource(source).target("12").load().migrate();
            JdbcTemplate jdbc = new JdbcTemplate(source);
            jdbc.update("INSERT INTO chat_session(session_id,title) VALUES ('legacy','旧标题')");
            jdbc.update("INSERT INTO chat_run(run_id,session_id,status) VALUES ('run','legacy','COMPLETED')");
            jdbc.update("INSERT INTO chat_message(id,run_id,message_seq,role,content,iteration) VALUES ('message','run',0,'user','旧问题',0)");
            jdbc.update("INSERT INTO ai_session(id,created_at,metadata) VALUES ('legacy',CURRENT_TIMESTAMP,'{}')");
            jdbc.update("INSERT INTO ai_session_index(session_id,attr_name,attr_value) VALUES ('legacy','principal','local-user')");
            jdbc.update("""
                    INSERT INTO ai_session_event(id,session_id,"timestamp",message_type,message_content,payload,metadata)
                    VALUES ('event','legacy',CURRENT_TIMESTAMP,'USER','旧问题','{}','{"runId":"run"}')
                    """);
            jdbc.update("INSERT INTO chat_checkpoint(session_id,run_id,state_data) VALUES ('legacy','run','{\"messages\":[]}')");
            jdbc.update("""
                    INSERT INTO git_change_set(session_id,change_set_id,repository,branch,base_commit_sha,status,commit_message)
                    VALUES ('legacy','changes','team/docs','main','abc','SUBMITTING','Agent-Change-Set: changes')
                    """);
            jdbc.update("INSERT INTO git_file_change(session_id,file_sequence,path,original_content,current_content) VALUES ('legacy',0,'empty.txt',NULL,'')");
            jdbc.update("INSERT INTO agent_memory(id,id_hash,namespace,key_name,value_json) VALUES ('old','hash','[\"users\",\"local-user\"]','prefs','{\"language\":\"中文\"}')");

            Flyway migration = Flyway.configure().dataSource(source)
                    .placeholders(Map.of("bootstrapAdminPasswordHash", TEST_HASH)).load();
            migration.migrate();
            assertThat(jdbc.queryForList("SELECT table_name FROM information_schema.columns WHERE column_name='user_id' AND is_nullable='NO'", String.class))
                    .containsAll(TABLES);
            for (String table : TABLES) {
                assertThat(jdbc.queryForList("SELECT user_id FROM " + table, UUID.class)).containsExactly(ADMIN);
            }
            assertThat(jdbc.queryForObject("SELECT title FROM chat_session", String.class)).isEqualTo("旧标题");
            assertThat(jdbc.queryForMap("SELECT original_content,current_content FROM git_file_change"))
                    .containsEntry("original_content", null).containsEntry("current_content", "");
            assertThat(jdbc.queryForObject("SELECT commit_message FROM git_change_set", String.class)).isEqualTo("Agent-Change-Set: changes");
            assertThat(jdbc.queryForObject("SELECT password_hash FROM user_account WHERE user_id=?", String.class, ADMIN)).isEqualTo(TEST_HASH);
            jdbc.update("UPDATE user_account SET password_hash='changed' WHERE user_id=?", ADMIN);
            migration.migrate();
            assertThat(jdbc.queryForObject("SELECT password_hash FROM user_account WHERE user_id=?", String.class, ADMIN)).isEqualTo("changed");
            assertThatThrownBy(() -> jdbc.update("INSERT INTO chat_session(session_id,title) VALUES ('anonymous','bad')"))
                    .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        }
    }
}
