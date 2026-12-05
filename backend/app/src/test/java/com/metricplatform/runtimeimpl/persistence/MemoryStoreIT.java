package com.metricplatform.runtimeimpl.persistence;

import static com.metricplatform.runtimeimpl.persistence.H2TestDatabase.ADMIN;

import java.nio.file.Path;
import java.util.List;
import com.metricplatform.runtimeimpl.account.AccountToolContext;
import org.springframework.ai.chat.model.ToolContext;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.stream.IntStream;

import com.metricplatform.runtimeimpl.persistence.service.MemoryStoreService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;

class MemoryStoreIT {
    @TempDir
    Path directory;

    private static final ToolContext CONTEXT = new ToolContext(Map.of(AccountToolContext.KEY,
            new AccountToolContext(ADMIN, null, null, 0, null)));
    @Test
    void readsAndReplacesMemoryThroughTheToolsAcrossRestarts() {
        JdbcTemplate jdbc = new JdbcTemplate(H2TestDatabase.dataSource(directory));
        String query = """
                {"namespace":["users","a/b"],"key":"prefs"}""";
        try (ConfigurableApplicationContext app = H2TestDatabase.startApp(directory)) {
            app.getBean(MemoryStoreService.class).put(ADMIN, List.of("users", "a/b"), "prefs", Map.of("old", "旧偏好"));
            jdbc.update("UPDATE agent_memory SET created_at = TIMESTAMP '2025-01-01'");
            ToolCallback get = app.getBean("getMemory", ToolCallback.class);
            assertThat(get.call(query, CONTEXT)).contains("找到", "旧偏好");
            assertThat(get.call("""
                    {"namespace":["users","a","b"],"key":"prefs"}""", CONTEXT)).contains("未找到");
            assertThat(app.getBean("saveMemory", ToolCallback.class).call("""
                    {"namespace":["users","a/b"],"key":"prefs","value":{"rules":["简洁"],"nested":{"on":true}}}
                    """, CONTEXT)).contains("已保存");
        }
        try (ConfigurableApplicationContext app = H2TestDatabase.startApp(directory)) {
            assertThat(app.getBean("getMemory", ToolCallback.class).call(query, CONTEXT)).contains("简洁", "nested").doesNotContain("old");
            assertThat(app.getBean(MemoryStoreService.class).find(ADMIN, List.of("users", "a/b"), "prefs").orElseThrow().getValue())
                    .isEqualTo(Map.of("rules", List.of("简洁"), "nested", Map.of("on", true)));
            assertThat(jdbc.queryForObject("SELECT created_at = TIMESTAMP '2025-01-01' FROM agent_memory", Boolean.class)).isTrue();
        }
    }

    @Test
    void concurrentSavesAtOneKeyLeaveOneCompleteValue() {
        try (ConfigurableApplicationContext app = H2TestDatabase.startApp(directory)) {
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
