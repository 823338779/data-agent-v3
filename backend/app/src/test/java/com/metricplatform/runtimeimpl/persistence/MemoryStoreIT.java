package com.metricplatform.runtimeimpl.persistence;

import static com.metricplatform.runtimeimpl.persistence.MultiAccountMigrationIT.ADMIN;

import java.util.List;
import com.metricplatform.runtimeimpl.account.AccountToolContext;
import org.springframework.ai.chat.model.ToolContext;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.stream.IntStream;

import com.metricplatform.runtimeimpl.RuntimeImplApplication;
import com.metricplatform.runtimeimpl.persistence.service.MemoryStoreService;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;

class MemoryStoreIT {
    private static final ToolContext CONTEXT = new ToolContext(Map.of(AccountToolContext.KEY,
            new AccountToolContext(ADMIN, null, null, 0, null)));
    @Test
    void readsAndReplacesLegacyMemoryThroughTheToolsAcrossRestarts() {
        try (PostgreSQLContainer db = new PostgreSQLContainer("postgres:16-alpine")) {
            db.start();
            DriverManagerDataSource source = new DriverManagerDataSource(
                    db.getJdbcUrl(), db.getUsername(), db.getPassword());
            Flyway.configure().dataSource(source).target("6").load().migrate();
            JdbcTemplate jdbc = new JdbcTemplate(source);
            jdbc.execute("""
                    CREATE TABLE spring_ai_store (pk_id BIGSERIAL PRIMARY KEY, id TEXT NOT NULL, id_hash CHAR(64) NOT NULL UNIQUE,
                        namespace TEXT, key_name VARCHAR(500), value_json TEXT, created_at TIMESTAMP, updated_at TIMESTAMP)
                    """);
            jdbc.update("""
                    INSERT INTO spring_ai_store (id, id_hash, namespace, key_name, value_json, created_at, updated_at)
                    VALUES ('eyJuYW1lc3BhY2UiOlsidXNlcnMiLCJhL2IiXSwia2V5IjoicHJlZnMifQ==',
                        '1930ac26be90554decb9341053fc1e18c9a1bd32b37630460b93db4df921db51',
                        '["users","a/b"]', 'prefs', '{"old":"旧偏好"}', '2025-01-01', '2025-01-01')
                    """);

            String query = """
                    {"namespace":["users","a/b"],"key":"prefs"}""";
            try (ConfigurableApplicationContext app = startApp(db)) {
                assertThat(jdbc.queryForObject("SELECT to_regclass('agent_memory') IS NOT NULL", Boolean.class)).isTrue();
                assertThat(jdbc.queryForObject("SELECT to_regclass('spring_ai_store') IS NULL", Boolean.class)).isTrue();
                ToolCallback get = app.getBean("getMemory", ToolCallback.class);
                assertThat(get.call(query, CONTEXT)).contains("找到", "旧偏好");
                assertThat(get.call("""
                        {"namespace":["users","a","b"],"key":"prefs"}""", CONTEXT)).contains("未找到");
                assertThat(app.getBean("saveMemory", ToolCallback.class).call("""
                        {"namespace":["users","a/b"],"key":"prefs","value":{"rules":["简洁"],"nested":{"on":true}}}
                        """, CONTEXT)).contains("已保存");
            }
            try (ConfigurableApplicationContext app = startApp(db)) {
                assertThat(app.getBean("getMemory", ToolCallback.class).call(query, CONTEXT)).contains("简洁", "nested").doesNotContain("old");
                assertThat(app.getBean(MemoryStoreService.class).find(ADMIN, List.of("users", "a/b"), "prefs").orElseThrow().getValue())
                        .isEqualTo(Map.of("rules", List.of("简洁"), "nested", Map.of("on", true)));
                assertThat(jdbc.queryForObject("SELECT created_at = TIMESTAMP '2025-01-01' FROM agent_memory", Boolean.class)).isTrue();
            }
        }
    }

    @Test
    void concurrentSavesAtOneKeyLeaveOneCompleteValue() {
        try (PostgreSQLContainer db = new PostgreSQLContainer("postgres:16-alpine")) {
            db.start();
            try (ConfigurableApplicationContext app = startApp(db)) {
                MemoryStoreService store = app.getBean(MemoryStoreService.class);
                List<String> root = List.of();
                List<CompletableFuture<Void>> writes = IntStream.range(0, 8)
                        .mapToObj(i -> CompletableFuture.runAsync(() ->
                                store.put(ADMIN, root, "并发", Map.of("writer", i, "items", List.of(i))))).toList();
                writes.forEach(CompletableFuture::join);
                Map<String, Object> value = store.find(ADMIN, root, "并发").orElseThrow().getValue();
                assertThat(value.get("items")).isEqualTo(List.of(value.get("writer")));
                assertThat(app.getBean(JdbcTemplate.class).queryForObject("SELECT count(*) FROM agent_memory", Integer.class)).isOne();
                store.put(ADMIN, root, "并发", null);
                assertThat(store.find(ADMIN, root, "并发").orElseThrow().getValue()).isNull();
                assertThat(app.getBean(JdbcTemplate.class).queryForObject("SELECT value_json FROM agent_memory", String.class))
                        .isEqualTo("null");
            }
        }
    }

    private static ConfigurableApplicationContext startApp(PostgreSQLContainer db) {
        return new SpringApplicationBuilder(RuntimeImplApplication.class).web(WebApplicationType.NONE)
                .run("--spring.datasource.url=" + db.getJdbcUrl(), "--spring.datasource.username=" + db.getUsername(),
                        "--spring.datasource.password=" + db.getPassword(), "--spring.config.import=",
                        "--spring.flyway.placeholders.bootstrapAdminPasswordHash=" + MultiAccountMigrationIT.TEST_HASH);
    }
}
