package com.metricplatform.runtimeimpl.persistence;

import com.metricplatform.runtimeimpl.RuntimeImplApplication;
import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.util.UUID;

/** 每个测试独享 PostgreSQL，同一测试可重启应用以验证数据持久化。 */
public final class PostgresTestDatabase implements BeforeEachCallback, AfterEachCallback {
    public static final UUID ADMIN = UUID.fromString("00000000-0000-0000-0000-000000000001");
    public static final String TEST_HASH = "$2a$12$abcdefghijklmnopqrstuuP0xDwGQNGXK9BeQKhkn9X8REjG0fPKK";
    private final PostgreSQLContainer database = new PostgreSQLContainer("postgres:16-alpine");

    @Override
    public void beforeEach(ExtensionContext context) { database.start(); }

    @Override
    public void afterEach(ExtensionContext context) { database.close(); }

    public DriverManagerDataSource dataSource() {
        return new DriverManagerDataSource(database.getJdbcUrl(), database.getUsername(), database.getPassword());
    }

    public ConfigurableApplicationContext startApp() {
        return new SpringApplicationBuilder(RuntimeImplApplication.class).web(WebApplicationType.NONE)
                .run("--spring.datasource.url=" + database.getJdbcUrl(),
                        "--spring.datasource.username=" + database.getUsername(),
                        "--spring.datasource.password=" + database.getPassword(), "--spring.config.import=",
                        "--spring.flyway.placeholders.bootstrapAdminPasswordHash=" + TEST_HASH);
    }
}
