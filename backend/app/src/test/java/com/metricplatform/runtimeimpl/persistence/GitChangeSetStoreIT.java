package com.metricplatform.runtimeimpl.persistence;

import static com.metricplatform.runtimeimpl.persistence.H2TestDatabase.ADMIN;

import java.nio.file.Path;
import java.util.UUID;
import com.metricplatform.runtimeimpl.git.GitChangeSet;
import com.metricplatform.runtimeimpl.git.GitChangeSet.FileChange;
import com.metricplatform.runtimeimpl.persistence.service.GitChangeSetStore;
import com.metricplatform.runtimeimpl.persistence.service.ChatSessionService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.dao.DataIntegrityViolationException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GitChangeSetStoreIT {
    @TempDir
    Path directory;

    @Test
    void restoresDraftAndUncertainSubmissionAcrossApplicationRestarts() {
        GitChangeSet draft = new GitChangeSet();
        draft.setId(UUID.randomUUID().toString());
        draft.setSessionId("editing");
        draft.setRepository("team/docs");
        draft.setBranch("main");
        draft.setBaseCommitSha("a".repeat(40));
        draft.getFiles().put("中文.txt", new FileChange("b".repeat(40), "原文\r\n", "修改\r\n"));
        draft.getFiles().put("empty.txt", new FileChange(null, null, ""));
        draft.getFiles().put("deleted.txt", new FileChange("c".repeat(40), "删除", null));
        try (ConfigurableApplicationContext app = H2TestDatabase.startApp(directory)) {
            app.getBean(ChatSessionService.class).createIfAbsent(ADMIN, "editing", "修改代码");
            app.getBean(GitChangeSetStore.class).save(ADMIN, draft);
            JdbcTemplate jdbc = app.getBean(JdbcTemplate.class);
            assertThat(jdbc.queryForList("SELECT column_name FROM information_schema.columns WHERE table_name = 'git_change_set'", String.class))
                    .contains("change_set_id", "repository", "branch", "base_commit_sha", "status", "commit_message", "committed_sha", "commit_url")
                    .doesNotContain("state_data");
            assertThat(jdbc.queryForObject("SELECT original_content FROM git_file_change WHERE path = '中文.txt'", String.class)).isEqualTo("原文\r\n");
        }
        try (ConfigurableApplicationContext app = H2TestDatabase.startApp(directory)) {
            GitChangeSetStore store = app.getBean(GitChangeSetStore.class);
            assertThat(store.find(ADMIN, "editing").orElseThrow()).isEqualTo(draft);
            assertThat(store.find(ADMIN, "editing").orElseThrow().getFiles().keySet()).containsExactly("中文.txt", "empty.txt", "deleted.txt");
            assertThat(store.find(ADMIN, "other")).isEmpty();
            GitChangeSet invalid = store.find(ADMIN, "editing").orElseThrow();
            invalid.setCommitMessage("这个更新必须随明细写入失败一起回滚");
            invalid.getFiles().put(null, new FileChange(null, null, "invalid path"));
            assertThatThrownBy(() -> store.save(ADMIN, invalid)).isInstanceOf(DataIntegrityViolationException.class);
            assertThat(store.find(ADMIN, "editing").orElseThrow()).isEqualTo(draft);
            draft.getFiles().remove("empty.txt");
            store.save(ADMIN, draft);
            assertThat(app.getBean(JdbcTemplate.class).queryForObject("SELECT count(*) FROM git_file_change", Integer.class)).isEqualTo(2);
            draft.setStatus(GitChangeSet.Status.SUBMITTING);
            draft.setCommitMessage("update\n\nAgent-Change-Set: " + draft.getId());
            store.save(ADMIN, draft);
        }
        try (ConfigurableApplicationContext app = H2TestDatabase.startApp(directory)) {
            GitChangeSetStore store = app.getBean(GitChangeSetStore.class);
            assertThat(store.find(ADMIN, "editing").orElseThrow()).isEqualTo(draft);
            draft.setStatus(GitChangeSet.Status.COMMITTED);
            draft.setCommittedSha("d".repeat(40));
            draft.setCommitUrl("https://git.example/commit/" + draft.getCommittedSha());
            store.save(ADMIN, draft);
            assertThat(store.find(ADMIN, "editing").orElseThrow()).isEqualTo(draft);
            assertThat(app.getBean(JdbcTemplate.class).queryForObject("SELECT count(*) FROM git_change_set", Integer.class)).isOne();
            draft.getFiles().put("large.txt", new FileChange("e".repeat(40), "x".repeat(21 * 1024 * 1024), null));
            store.save(ADMIN, draft);
            assertThat(store.find(ADMIN, "editing").orElseThrow()).isEqualTo(draft);
            draft.getFiles().clear();
            for (int index = 0; index < 11000; index++) {
                draft.getFiles().put("file-" + index + ".txt", new FileChange(null, null, ""));
            }
            store.save(ADMIN, draft);
            assertThat(store.find(ADMIN, "editing").orElseThrow()).isEqualTo(draft);
            app.getBean(ChatSessionService.class).delete(ADMIN, "editing");
            assertThat(store.find(ADMIN, "editing")).isEmpty();
            assertThat(app.getBean(JdbcTemplate.class).queryForObject("SELECT count(*) FROM git_file_change", Integer.class)).isZero();
        }
    }
}
