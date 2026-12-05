package com.metricplatform.runtimeimpl.account;

import com.metricplatform.runtimeimpl.RuntimeImplApplication;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.util.Base64;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class PostgresAccountStartupIT {
    @Test
    void accountsAndEncryptedRepositoryConfigurationSurviveApplicationRestart() {
        try (var database = new PostgreSQLContainer("postgres:16-alpine")) {
            database.start();
            UUID userId;
            try (var app = start(database)) {
                var accounts = app.getBean(AccountService.class);
                userId = accounts.register("postgres-user", "test-password").userId();
                accounts.saveConfiguration(userId, "team/metric_store", "test-gitea-token", 0);
                var jdbc = app.getBean(JdbcTemplate.class);
                assertThat(jdbc.queryForObject("SELECT version()", String.class)).startsWith("PostgreSQL");
                assertThat(jdbc.queryForObject("SELECT gitea_token_ciphertext FROM user_repository_config WHERE user_id=?",
                        String.class, userId)).doesNotContain("test-gitea-token");
            }
            try (var app = start(database)) {
                var accounts = app.getBean(AccountService.class);
                var context = accounts.toolContext(userId);
                assertThat(context.repository()).isEqualTo("team/metric_store");
                assertThat(context.token()).isEqualTo("test-gitea-token");
                assertThat(context.configVersion()).isEqualTo(1);
            }
        }
    }

    private ConfigurableApplicationContext start(PostgreSQLContainer database) {
        return new SpringApplicationBuilder(RuntimeImplApplication.class).web(WebApplicationType.NONE)
                .run("--spring.config.import=", "--spring.datasource.url=" + database.getJdbcUrl(),
                        "--spring.datasource.username=" + database.getUsername(),
                        "--spring.datasource.password=" + database.getPassword(),
                        "--spring.flyway.placeholders.bootstrapAdminPasswordHash=$2a$12$abcdefghijklmnopqrstuuP0xDwGQNGXK9BeQKhkn9X8REjG0fPKK",
                        "--app.account.token-encryption-key=" + Base64.getEncoder().encodeToString(new byte[32]));
    }
}
