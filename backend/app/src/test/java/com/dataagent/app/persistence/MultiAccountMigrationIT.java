package com.dataagent.app.persistence;

import static com.dataagent.app.persistence.PostgresTestDatabase.ADMIN;
import static com.dataagent.app.persistence.PostgresTestDatabase.TEST_HASH;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.dataagent.model.git.GitChangeSet;
import com.dataagent.model.git.GitChangeSet.FileChange;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MultiAccountMigrationIT {
    static final List<String> TABLES = List.of("chat_session", "chat_run", "chat_message", "ai_session",
            "ai_session_index", "ai_session_event", "chat_checkpoint", "git_change_set", "git_file_change", "agent_memory");

    @ParameterizedTest
    @ValueSource(strings = {"", "plaintext-password", "$2a$12$invalid"})
    void refusesMissingOrMalformedBootstrapHashBeforeTakingOwnership(String passwordHash) {
        try (PostgreSQLContainer db = new PostgreSQLContainer("postgres:16-alpine")) {
            db.start();
            DriverManagerDataSource source = new DriverManagerDataSource(db.getJdbcUrl(), db.getUsername(), db.getPassword());
            Flyway.configure().dataSource(source).target("12").load().migrate();
            try (TestMybatisClient client = new TestMybatisClient(source)) {
                TestSqlMapper sql = client.sql();
                sql.execute("INSERT INTO chat_session(session_id,title) VALUES ('legacy','旧标题')");
                assertThatThrownBy(() -> Flyway.configure().dataSource(source)
                        .placeholders(Map.of("bootstrapAdminPasswordHash", passwordHash)).load().migrate())
                        .hasStackTraceContaining("bootstrapAdminPasswordHash 必须提供有效的 BCrypt 哈希");
                assertThat(sql.isRelationMissing("user_account")).isTrue();
                assertThat(sql.selectString("SELECT title FROM chat_session")).isEqualTo("旧标题");
                assertThat(sql.selectInteger("SELECT count(*) FROM information_schema.columns WHERE table_name='chat_session' AND column_name='user_id'"))
                        .isZero();
            }
        }
    }

    @Test
    void migratesEveryLegacyRowToAdminWithoutResettingCredentialsOrChangingData() {
        try (PostgreSQLContainer db = new PostgreSQLContainer("postgres:16-alpine")) {
            db.start();
            DriverManagerDataSource source = new DriverManagerDataSource(db.getJdbcUrl(), db.getUsername(), db.getPassword());
            Flyway.configure().dataSource(source).target("12").load().migrate();
            try (TestMybatisClient client = new TestMybatisClient(source)) {
                TestSqlMapper sql = client.sql();
                sql.execute("INSERT INTO chat_session(session_id,title) VALUES ('legacy','旧标题')");
                sql.execute("INSERT INTO chat_run(run_id,session_id,status) VALUES ('run','legacy','COMPLETED')");
                sql.execute("INSERT INTO chat_message(id,run_id,message_seq,role,content,iteration) VALUES ('message','run',0,'user','旧问题',0)");
                sql.execute("INSERT INTO ai_session(id,created_at,metadata) VALUES ('legacy',CURRENT_TIMESTAMP,'{}')");
                sql.execute("INSERT INTO ai_session_index(session_id,attr_name,attr_value) VALUES ('legacy','principal','local-user')");
                sql.execute("""
                        INSERT INTO ai_session_event(id,session_id,"timestamp",message_type,message_content,payload,metadata)
                        VALUES ('event','legacy',CURRENT_TIMESTAMP,'USER','旧问题','{}','{"runId":"run"}')
                        """);
                sql.execute("INSERT INTO chat_checkpoint(session_id,run_id,state_data) VALUES ('legacy','run','{\"messages\":[]}')");
                sql.execute("""
                        INSERT INTO git_change_set(session_id,change_set_id,repository,branch,base_commit_sha,status,commit_message)
                        VALUES ('legacy','changes','team/docs','main','abc','SUBMITTING','Agent-Change-Set: changes')
                        """);
                sql.execute("INSERT INTO git_file_change(session_id,file_sequence,path,original_content,current_content) VALUES ('legacy',0,'empty.txt',NULL,'')");
                sql.execute("INSERT INTO agent_memory(id,id_hash,namespace,key_name,value_json) VALUES ('old','hash','[\"users\",\"local-user\"]','prefs','{\"language\":\"中文\"}')");

                Flyway migration = Flyway.configure().dataSource(source).target("13")
                        .placeholders(Map.of("bootstrapAdminPasswordHash", TEST_HASH)).load();
                migration.migrate();
                assertThat(sql.selectStrings("SELECT table_name FROM information_schema.columns WHERE column_name='user_id' AND is_nullable='NO'"))
                        .containsAll(TABLES);
                for (String table : TABLES) {
                    assertThat(sql.selectUuids("SELECT user_id FROM " + table)).containsExactly(ADMIN);
                }
                assertThat(sql.selectString("SELECT title FROM chat_session")).isEqualTo("旧标题");
                assertThat(sql.selectMap("SELECT original_content,current_content FROM git_file_change"))
                        .containsEntry("original_content", null).containsEntry("current_content", "");
                assertThat(sql.selectString("SELECT commit_message FROM git_change_set")).isEqualTo("Agent-Change-Set: changes");
                assertThat(sql.selectString("SELECT password_hash FROM user_account WHERE user_id='" + ADMIN + "'"))
                        .isEqualTo(TEST_HASH);
                sql.execute("UPDATE user_account SET password_hash='changed' WHERE user_id='" + ADMIN + "'");
                migration.migrate();
                assertThat(sql.selectString("SELECT password_hash FROM user_account WHERE user_id='" + ADMIN + "'"))
                        .isEqualTo("changed");
                assertThatThrownBy(() -> sql.execute("INSERT INTO chat_session(session_id,title) VALUES ('anonymous','bad')"))
                        .isInstanceOf(DataIntegrityViolationException.class);
            }
        }
    }

    @Test
    void createsOnlyTheCompleteCheckpointSchema() {
        try (PostgreSQLContainer db = new PostgreSQLContainer("postgres:16-alpine")) {
            db.start();
            DriverManagerDataSource dataSource = new DriverManagerDataSource(
                    db.getJdbcUrl(), db.getUsername(), db.getPassword());
            Flyway.configure().dataSource(dataSource).target("8").load().migrate();
            try (TestMybatisClient client = new TestMybatisClient(dataSource)) {
                TestSqlMapper sql = client.sql();
                assertThat(sql.selectStrings("SELECT conname FROM pg_constraint WHERE conrelid = 'chat_checkpoint'::regclass"))
                        .contains("chat_checkpoint_check");
                Flyway.configure().dataSource(dataSource).placeholders(Map.of("bootstrapAdminPasswordHash", TEST_HASH)).load().migrate();
                assertThat(sql.selectTableColumns("chat_checkpoint"))
                        .containsExactlyInAnyOrder("user_id", "checkpoint_id", "session_id", "run_id", "model_messages", "pending_question", "business_data", "created_at", "updated_at", "is_deleted", "deleted_at");
                assertThat(sql.isRelationMissing("public.chat_model_message")).isTrue();
            }
        }
    }

    @Test
    void migratesExistingJsonDraftWithoutLosingNullOrEmptyFileContents() throws Exception {
        try (PostgreSQLContainer db = new PostgreSQLContainer("postgres:16-alpine")) {
            db.start();
            DriverManagerDataSource source = new DriverManagerDataSource(db.getJdbcUrl(), db.getUsername(), db.getPassword());
            Flyway.configure().dataSource(source).target("11").load().migrate();
            try (TestMybatisClient client = new TestMybatisClient(source)) {
                TestSqlMapper sql = client.sql();
                sql.execute("INSERT INTO chat_session (session_id, title) VALUES ('legacy', '旧草稿')");
                GitChangeSet legacy = new GitChangeSet();
                legacy.setId(UUID.randomUUID().toString());
                legacy.setSessionId("legacy");
                legacy.setRepository("team/docs");
                legacy.setBranch("feature/example");
                legacy.setBaseCommitSha("a".repeat(40));
                legacy.setStatus(GitChangeSet.Status.SUBMITTING);
                legacy.setCommitMessage("update\n\nAgent-Change-Set: " + legacy.getId());
                legacy.getFiles().put("new.txt", new FileChange(null, null, ""));
                legacy.getFiles().put("deleted.txt", new FileChange("b".repeat(40), "原文\r\n", null));
                sql.insertVersion11Draft("legacy", new ObjectMapper().writeValueAsString(legacy));
                Flyway.configure().dataSource(source).target("12").load().migrate();
                assertThat(sql.selectMap("SELECT repository, branch, base_commit_sha, status, commit_message FROM git_change_set"))
                        .containsEntry("repository", legacy.getRepository()).containsEntry("branch", legacy.getBranch())
                        .containsEntry("base_commit_sha", legacy.getBaseCommitSha()).containsEntry("status", "SUBMITTING")
                        .containsEntry("commit_message", legacy.getCommitMessage());
                assertThat(sql.selectMap("SELECT original_content, current_content FROM git_file_change WHERE path='new.txt'"))
                        .containsEntry("original_content", null).containsEntry("current_content", "");
                assertThat(sql.selectMap("SELECT original_content, current_content FROM git_file_change WHERE path='deleted.txt'"))
                        .containsEntry("original_content", "原文\r\n").containsEntry("current_content", null);
                assertThat(sql.selectStrings("SELECT data_type FROM information_schema.columns WHERE table_name IN ('git_change_set', 'git_file_change')"))
                        .doesNotContain("json", "jsonb");
                sql.deleteChangeSetBySession("legacy");
                assertThat(sql.selectInteger("SELECT count(*) FROM git_file_change")).isZero();
            }
        }
    }

    @Test
    void migratesLegacyMemoryWithoutChangingIdentityValueOrTimestamps() {
        try (PostgreSQLContainer db = new PostgreSQLContainer("postgres:16-alpine")) {
            db.start();
            DriverManagerDataSource source = new DriverManagerDataSource(
                    db.getJdbcUrl(), db.getUsername(), db.getPassword());
            Flyway.configure().dataSource(source).target("6").load().migrate();
            try (TestMybatisClient client = new TestMybatisClient(source)) {
                TestSqlMapper sql = client.sql();
                sql.execute("""
                        CREATE TABLE spring_ai_store (pk_id BIGSERIAL PRIMARY KEY, id TEXT NOT NULL, id_hash CHAR(64) NOT NULL UNIQUE,
                            namespace TEXT, key_name VARCHAR(500), value_json TEXT, created_at TIMESTAMP, updated_at TIMESTAMP)
                        """);
                sql.execute("""
                        INSERT INTO spring_ai_store (id, id_hash, namespace, key_name, value_json, created_at, updated_at)
                        VALUES ('eyJuYW1lc3BhY2UiOlsidXNlcnMiLCJhL2IiXSwia2V5IjoicHJlZnMifQ==',
                            '1930ac26be90554decb9341053fc1e18c9a1bd32b37630460b93db4df921db51',
                            '["users","a/b"]', 'prefs', '{"old":"旧偏好"}', '2025-01-01', '2025-01-01')
                        """);

                Flyway.configure().dataSource(source).target("10").load().migrate();
                assertThat(sql.isRelationMissing("spring_ai_store")).isTrue();
                assertThat(sql.selectMap("SELECT id, namespace, key_name, value_json FROM agent_memory"))
                        .containsEntry("id", "eyJuYW1lc3BhY2UiOlsidXNlcnMiLCJhL2IiXSwia2V5IjoicHJlZnMifQ==")
                        .containsEntry("namespace", "[\"users\",\"a/b\"]").containsEntry("key_name", "prefs")
                        .containsEntry("value_json", "{\"old\":\"旧偏好\"}");
                assertThat(sql.selectBoolean("SELECT created_at = TIMESTAMP '2025-01-01' FROM agent_memory")).isTrue();
            }
        }
    }
}
