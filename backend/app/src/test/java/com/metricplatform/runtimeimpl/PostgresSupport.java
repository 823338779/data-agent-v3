package com.metricplatform.runtimeimpl;

import java.io.IOException;
import java.io.UncheckedIOException;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** 真实 PostgreSQL 集成测试，不依赖 Docker 或开发数据库。 */
public abstract class PostgresSupport {
    /** 测试类共享的临时 PostgreSQL 进程，每个测试使用独立的会话数据。 */
    private static final EmbeddedPostgres DATABASE = start();

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> DATABASE.getJdbcUrl("postgres", "postgres"));
        registry.add("spring.datasource.username", () -> "postgres");
        registry.add("spring.datasource.password", () -> "");
    }

    private static EmbeddedPostgres start() {
        try {
            return EmbeddedPostgres.builder().setServerConfig("unix_socket_directories", "").start();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
