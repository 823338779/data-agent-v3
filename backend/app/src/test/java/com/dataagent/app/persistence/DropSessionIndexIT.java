package com.dataagent.app.persistence;

import java.util.Map;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static com.dataagent.app.persistence.PostgresTestDatabase.ADMIN;
import static com.dataagent.app.persistence.PostgresTestDatabase.TEST_HASH;
import static org.assertj.core.api.Assertions.assertThat;

class DropSessionIndexIT {
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void removesUnusedIndexForExistingAndFreshDatabases(boolean upgrading) {
        try (PostgreSQLContainer database = new PostgreSQLContainer("postgres:16-alpine")) {
            database.start();
            DriverManagerDataSource source = new DriverManagerDataSource(database.getJdbcUrl(), database.getUsername(), database.getPassword());
            try (TestMybatisClient client = new TestMybatisClient(source)) {
                TestSqlMapper sql = client.sql();
                if (upgrading) {
                    Flyway.configure().dataSource(source).target("13")
                            .placeholders(Map.of("bootstrapAdminPasswordHash", TEST_HASH)).load().migrate();
                    sql.insertLegacySession(ADMIN, "existing", "保留的会话");
                    sql.insertVersion13AiSession(ADMIN, "existing");
                    sql.insertVersion13AiSessionIndex(ADMIN, "existing");
                }

                Flyway migration = Flyway.configure().dataSource(source).target("14")
                        .placeholders(Map.of("bootstrapAdminPasswordHash", TEST_HASH)).load();
                migration.migrate();
                migration.migrate();

                assertThat(sql.isRelationMissing("public.ai_session_index")).isTrue();
                assertThat(sql.selectString("SELECT username FROM user_account WHERE user_id='" + ADMIN + "'"))
                        .isEqualTo("admin");
                if (upgrading) {
                    assertThat(sql.selectString("SELECT title FROM chat_session WHERE user_id='" + ADMIN + "' AND session_id='existing'"))
                            .isEqualTo("保留的会话");
                    assertThat(sql.selectInteger("SELECT count(*) FROM ai_session WHERE user_id='" + ADMIN + "' AND id='existing'"))
                            .isOne();
                }
            }
        }
    }
}
