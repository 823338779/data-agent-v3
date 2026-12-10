package com.dataagent.app.account;

import com.dataagent.app.RuntimeImplApplication;
import com.dataagent.app.persistence.TestSqlMapper;
import com.dataagent.model.account.AccountToolContext;
import com.dataagent.persistence.entity.UserRepositoryConfigEntity;
import com.dataagent.persistence.service.UserRepositoryConfigService;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.util.Base64;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class PostgresAccountStartupIT {
    @Configuration
    @MapperScan(basePackageClasses = TestSqlMapper.class)
    static class TestMappers { }

    @Test
    void accountsAndEncryptedRepositoryConfigurationSurviveApplicationRestart() {
        try (PostgreSQLContainer database = new PostgreSQLContainer("postgres:16-alpine")) {
            database.start();
            UUID userId;
            try (ConfigurableApplicationContext app = start(database)) {
                AccountService accounts = app.getBean(AccountService.class);
                userId = accounts.register("postgres-user", "test-password").userId();
                accounts.saveConfiguration(userId, "team/metric_store", "test-gitea-token", 0);
                TestSqlMapper sql = app.getBean(TestSqlMapper.class);
                assertThat(sql.selectPostgresVersion()).startsWith("PostgreSQL");
                UserRepositoryConfigEntity stored = app.getBean(UserRepositoryConfigService.class).getById(userId);
                assertThat(stored.getGiteaTokenCiphertext()).doesNotContain("test-gitea-token");
            }
            try (ConfigurableApplicationContext app = start(database)) {
                AccountService accounts = app.getBean(AccountService.class);
                AccountToolContext context = accounts.toolContext(userId);
                assertThat(context.repository()).isEqualTo("team/metric_store");
                assertThat(context.token()).isEqualTo("test-gitea-token");
                assertThat(context.configVersion()).isEqualTo(1);
            }
        }
    }

    private ConfigurableApplicationContext start(PostgreSQLContainer database) {
        return new SpringApplicationBuilder(RuntimeImplApplication.class, TestMappers.class).web(WebApplicationType.NONE)
                .run("--spring.config.import=", "--spring.datasource.url=" + database.getJdbcUrl(),
                        "--spring.datasource.username=" + database.getUsername(),
                        "--spring.datasource.password=" + database.getPassword(),
                        "--spring.flyway.placeholders.bootstrapAdminPasswordHash=$2a$12$abcdefghijklmnopqrstuuP0xDwGQNGXK9BeQKhkn9X8REjG0fPKK",
                        "--app.account.token-encryption-key=" + Base64.getEncoder().encodeToString(new byte[32]));
    }
}
