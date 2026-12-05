package com.metricplatform.runtimeimpl.persistence;

import java.nio.file.Path;
import java.util.Map;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class H2BootstrapIT {
    @TempDir
    Path directory;

    @ParameterizedTest
    @ValueSource(strings = {"", "invalid"})
    void allowsCorrectingTheInitialHashAndPreservesAnExistingAccount(String invalidHash) {
        assertThatThrownBy(() -> migrate(invalidHash)).hasStackTraceContaining("bootstrapAdminPasswordHash");
        migrate(H2TestDatabase.TEST_HASH);
        JdbcTemplate jdbc = new JdbcTemplate(H2TestDatabase.dataSource(directory));
        assertThat(jdbc.queryForObject("SELECT password_hash FROM user_account WHERE username='admin'", String.class))
                .isEqualTo(H2TestDatabase.TEST_HASH);
        jdbc.update("UPDATE user_account SET password_hash='changed' WHERE username='admin'");
        migrate("");
        assertThat(jdbc.queryForObject("SELECT password_hash FROM user_account WHERE username='admin'", String.class))
                .isEqualTo("changed");
    }

    private void migrate(String passwordHash) {
        Flyway.configure().dataSource(H2TestDatabase.dataSource(directory)).locations("classpath:db/h2")
                .placeholders(Map.of("bootstrapAdminPasswordHash", passwordHash)).load().migrate();
    }
}
