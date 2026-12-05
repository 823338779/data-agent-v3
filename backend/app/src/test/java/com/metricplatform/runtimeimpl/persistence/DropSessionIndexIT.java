package com.metricplatform.runtimeimpl.persistence;

import java.util.Map;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static com.metricplatform.runtimeimpl.persistence.PostgresTestDatabase.ADMIN;
import static com.metricplatform.runtimeimpl.persistence.PostgresTestDatabase.TEST_HASH;
import static org.assertj.core.api.Assertions.assertThat;

class DropSessionIndexIT {
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void removesUnusedIndexForExistingAndFreshDatabases(boolean upgrading) {
        try (var database = new PostgreSQLContainer("postgres:16-alpine")) {
            database.start();
            var source = new DriverManagerDataSource(database.getJdbcUrl(), database.getUsername(), database.getPassword());
            var jdbc = new JdbcTemplate(source);
            if (upgrading) {
                Flyway.configure().dataSource(source).target("13")
                        .placeholders(Map.of("bootstrapAdminPasswordHash", TEST_HASH)).load().migrate();
                jdbc.update("INSERT INTO chat_session(user_id,session_id,title) VALUES (?, 'existing', '保留的会话')", ADMIN);
                jdbc.update("INSERT INTO ai_session(user_id,id,created_at,metadata) VALUES (?, 'existing', CURRENT_TIMESTAMP, '{}')", ADMIN);
                jdbc.update("INSERT INTO ai_session_index(user_id,session_id,attr_name,attr_value) VALUES (?, 'existing', 'principal', 'admin')", ADMIN);
            }

            var migration = Flyway.configure().dataSource(source)
                    .placeholders(Map.of("bootstrapAdminPasswordHash", TEST_HASH)).load();
            migration.migrate();
            migration.migrate();

            assertThat(jdbc.queryForObject("SELECT to_regclass('public.ai_session_index') IS NULL", Boolean.class)).isTrue();
            assertThat(jdbc.queryForObject("SELECT username FROM user_account WHERE user_id=?", String.class, ADMIN)).isEqualTo("admin");
            if (upgrading) {
                assertThat(jdbc.queryForObject("SELECT title FROM chat_session WHERE user_id=? AND session_id='existing'", String.class, ADMIN))
                        .isEqualTo("保留的会话");
                assertThat(jdbc.queryForObject("SELECT count(*) FROM ai_session WHERE user_id=? AND id='existing'", Integer.class, ADMIN)).isOne();
            }
        }
    }
}
