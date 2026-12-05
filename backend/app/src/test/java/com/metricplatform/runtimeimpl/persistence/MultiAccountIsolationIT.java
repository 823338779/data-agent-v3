package com.metricplatform.runtimeimpl.persistence;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.metricplatform.runtimeimpl.RuntimeImplApplication;
import com.metricplatform.runtimeimpl.git.GitChangeSet;
import com.metricplatform.runtimeimpl.git.GitChangeSet.FileChange;
import com.metricplatform.runtimeimpl.persistence.service.GitChangeSetStore;
import com.metricplatform.runtimeimpl.persistence.service.MemoryStoreService;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MultiAccountIsolationIT {
    @Test
    void scopesHistoryRunsCheckpointsDraftsAndSameKeyMemoryToTheBoundUser() {
        try (PostgreSQLContainer db = new PostgreSQLContainer("postgres:16-alpine")) {
            db.start();
            try (ConfigurableApplicationContext app = start(db)) {
                UUID alice = MultiAccountMigrationIT.ADMIN;
                UUID bob = UUID.randomUUID();
                JdbcTemplate jdbc = app.getBean(JdbcTemplate.class);
                jdbc.update("INSERT INTO user_account(user_id,username,password_hash) VALUES (?,'bob','test')", bob);
                PostgresSaver persistence = app.getBean(PostgresSaver.class);
                Saver a = persistence.forUser(alice);
                Saver b = persistence.forUser(bob);
                String run = a.begin("a-session", new UserMessage("A 的问题")).getRunId();
                a.finishCompleted(run, 1, 1, Map.of("messages", List.of(), "secret", "A"), new AssistantMessage("A 的回答"));
                String bRun = b.begin("b-session", new UserMessage("B 的问题")).getRunId();
                assertThat(b.recent()).extracting(ConversationSummary::getSessionId).containsExactly("b-session");
                assertThat(b.snapshot("a-session")).isEmpty();
                assertThatThrownBy(() -> b.begin("a-session", new UserMessage("夺取会话"))).hasMessage("会话不存在");
                assertThatThrownBy(() -> b.clear("a-session")).hasMessage("会话不存在");
                assertThatThrownBy(() -> b.appendAssistant(run, 2, 1, new AssistantMessage("跨账号写入")))
                        .isInstanceOf(RuntimeException.class);
                assertThatThrownBy(() -> a.appendAssistant(bRun, 1, 1, new AssistantMessage("跨账号活动运行")))
                        .isInstanceOf(IllegalStateException.class);
                assertThat(b.snapshot("b-session").orElseThrow().getRuns().get(0).getMessages()).hasSize(1);
                CheckpointSaver checkpoints = app.getBean(CheckpointSaver.class);
                assertThat(checkpoints.getLatest(bob, "a-session")).isEmpty();
                assertThatThrownBy(() -> checkpoints.put(bob, "a-session", run, Map.of("messages", List.of())))
                        .isInstanceOf(DataIntegrityViolationException.class);
                assertThatThrownBy(() -> checkpoints.put(alice, "a-session", bRun, Map.of("messages", List.of())))
                        .isInstanceOf(DataIntegrityViolationException.class);
                String otherRun = a.begin("a-other-session", new UserMessage("同用户的其他会话")).getRunId();
                assertThatThrownBy(() -> checkpoints.put(alice, "a-session", otherRun, Map.of("messages", List.of())))
                        .isInstanceOf(DataIntegrityViolationException.class);

                GitChangeSetStore drafts = app.getBean(GitChangeSetStore.class);
                GitChangeSet draft = draft("a-session");
                drafts.save(alice, draft);
                assertThat(drafts.find(bob, "a-session")).isEmpty();
                draft.getFiles().put("secret.txt", new FileChange(null, null, "overwrite"));
                assertThatThrownBy(() -> drafts.save(bob, draft)).hasMessage("会话不存在");
                drafts.delete(bob, "a-session");
                assertThat(drafts.find(alice, "a-session").orElseThrow().getFiles().get("secret.txt").currentContent()).isEqualTo("A");
                draft.setStatus(GitChangeSet.Status.SUBMITTING);
                drafts.save(alice, draft);
                assertThatThrownBy(() -> a.clear("a-session")).hasMessage("提交结果尚未确认");
                assertThat(a.snapshot("a-session").orElseThrow().getRuns()).hasSize(1);

                MemoryStoreService memory = app.getBean(MemoryStoreService.class);
                List<String> namespace = List.of("users", "local-user");
                memory.put(alice, namespace, "prefs", Map.of("name", "A"));
                assertThat(memory.find(bob, namespace, "prefs")).isEmpty();
                memory.put(bob, namespace, "prefs", Map.of("name", "B"));
                memory.put(alice, namespace, "prefs", Map.of("name", "A2"));
                assertThat(memory.find(alice, namespace, "prefs").orElseThrow().getValue()).isEqualTo(Map.of("name", "A2"));
                assertThat(memory.find(bob, namespace, "prefs").orElseThrow().getValue()).isEqualTo(Map.of("name", "B"));

                assertThatThrownBy(() -> jdbc.update("INSERT INTO chat_run(user_id,run_id,session_id,status) VALUES (?,'wrong','a-session','COMPLETED')", bob))
                        .isInstanceOf(DataIntegrityViolationException.class);
                assertThatThrownBy(() -> jdbc.update("INSERT INTO git_file_change(user_id,session_id,file_sequence,path) VALUES (?,'a-session',99,'wrong')", bob))
                        .isInstanceOf(DataIntegrityViolationException.class);
                assertThatThrownBy(() -> jdbc.update("""
                        INSERT INTO ai_session_event(user_id,id,session_id,"timestamp",message_type,payload,metadata)
                        VALUES (?,'wrong','b-session',CURRENT_TIMESTAMP,'USER','{}',?)
                        """, bob, "{\"runId\":\"" + run + "\"}"))
                        .isInstanceOf(DataIntegrityViolationException.class);
                assertThat(jdbc.queryForObject("SELECT count(*) FROM ai_session_event WHERE user_id=? AND session_id='a-session'", Integer.class, alice)).isEqualTo(2);
            }
        }
    }

    private static GitChangeSet draft(String sessionId) {
        GitChangeSet draft = new GitChangeSet();
        draft.setId(UUID.randomUUID().toString());
        draft.setSessionId(sessionId);
        draft.setRepository("shared/repo");
        draft.setBranch("main");
        draft.setBaseCommitSha("a".repeat(40));
        draft.getFiles().put("secret.txt", new FileChange(null, null, "A"));
        return draft;
    }

    private static ConfigurableApplicationContext start(PostgreSQLContainer db) {
        return new SpringApplicationBuilder(RuntimeImplApplication.class).web(WebApplicationType.NONE)
                .run("--spring.datasource.url=" + db.getJdbcUrl(), "--spring.datasource.username=" + db.getUsername(),
                        "--spring.datasource.password=" + db.getPassword(), "--spring.config.import=",
                        "--spring.flyway.placeholders.bootstrapAdminPasswordHash=" + MultiAccountMigrationIT.TEST_HASH);
    }
}
