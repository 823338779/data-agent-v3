package com.datagent.session;

import java.util.UUID;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** 测试类共用独立容器，业务连接参数完全来自该容器。 */
public abstract class PostgresTest {
    /** 测试会话创建时绑定的指标平台环境标识。 */
    protected static final UUID ENVIRONMENT_ID = UUID.randomUUID();

    private static final PostgreSQLContainer DATABASE = new PostgreSQLContainer("postgres:16.9-alpine");

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry registry) {
        DATABASE.start();
        registry.add("spring.datasource.url", DATABASE::getJdbcUrl);
        registry.add("spring.datasource.username", DATABASE::getUsername);
        registry.add("spring.datasource.password", DATABASE::getPassword);
    }
}
