package com.dataagent.app.persistence;

import com.dataagent.model.persistence.CheckpointState;

import com.dataagent.model.persistence.ConversationSummary;
import com.dataagent.app.PostgresSaver;
import com.dataagent.model.account.AccountIdentity;
import com.dataagent.runtime.persistence.CheckpointSaver;
import com.dataagent.runtime.persistence.Saver;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.dataagent.model.git.GitChangeSet;
import com.dataagent.model.git.GitChangeSet.FileChange;
import com.dataagent.persistence.service.GitChangeSetStore;
import com.dataagent.persistence.service.MemoryStoreService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MultiAccountIsolationIT {
    @RegisterExtension
    final PostgresTestDatabase database = new PostgresTestDatabase();

    @Test
    void scopesHistoryRunsCheckpointsDraftsAndSameKeyMemoryToTheExplicitIdentity() {
        try (ConfigurableApplicationContext app = database.startApp()) {
            UUID alice = PostgresTestDatabase.ADMIN;
            UUID bob = UUID.randomUUID();
            JdbcTemplate jdbc = app.getBean(JdbcTemplate.class);
            jdbc.update("INSERT INTO user_account(user_id,username,password_hash) VALUES (?,'bob','test')", bob);
            Saver saver = app.getBean(PostgresSaver.class);
            AccountIdentity a = new AccountIdentity(alice);
            AccountIdentity b = new AccountIdentity(bob);
            String run = saver.begin(a, "a-session", new UserMessage("A 的问题"), null, true).getRunId();
            saver.finishCompleted(a, run, 1, 1, CheckpointState.fromLegacy(Map.of("messages", List.of(), "secret", "A")), new AssistantMessage("A 的回答"));
            String bRun = saver.begin(b, "b-session", new UserMessage("B 的问题"), null, true).getRunId();
            assertThat(saver.recent(b)).extracting(ConversationSummary::getSessionId).containsExactly("b-session");
            assertThat(saver.snapshot(b, "a-session", true)).isEmpty();
            assertThatThrownBy(() -> saver.begin(b, "a-session", new UserMessage("夺取会话"), null, true)).hasMessage("会话不存在");
            assertThatThrownBy(() -> saver.clear(b, "a-session")).hasMessage("会话不存在");
            assertThatThrownBy(() -> saver.appendAssistant(b, run, 2, 1, new AssistantMessage("跨账号写入")))
                    .isInstanceOf(RuntimeException.class);
            assertThatThrownBy(() -> saver.appendAssistant(a, bRun, 1, 1, new AssistantMessage("跨账号活动运行")))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(saver.snapshot(b, "b-session", true).orElseThrow().getRuns().get(0).getMessages()).hasSize(1);
            CheckpointSaver checkpoints = app.getBean(CheckpointSaver.class);
            assertThat(checkpoints.getLatest(bob, "a-session")).isEmpty();
            assertThatThrownBy(() -> checkpoints.put(bob, "a-session", run, CheckpointState.fromLegacy(Map.of("messages", List.of()))))
                    .isInstanceOf(DataIntegrityViolationException.class);
            assertThatThrownBy(() -> checkpoints.put(alice, "a-session", bRun, CheckpointState.fromLegacy(Map.of("messages", List.of()))))
                    .isInstanceOf(DataIntegrityViolationException.class);
            String otherRun = saver.begin(a, "a-other-session", new UserMessage("同用户的其他会话"), null, true).getRunId();
            assertThatThrownBy(() -> checkpoints.put(alice, "a-session", otherRun, CheckpointState.fromLegacy(Map.of("messages", List.of()))))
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
            assertThatThrownBy(() -> saver.clear(a, "a-session")).hasMessage("提交结果尚未确认");
            assertThat(saver.snapshot(a, "a-session", true).orElseThrow().getRuns()).hasSize(1);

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
}
