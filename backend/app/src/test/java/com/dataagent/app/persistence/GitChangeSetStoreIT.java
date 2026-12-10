package com.dataagent.app.persistence;

import static com.dataagent.app.persistence.PostgresTestDatabase.ADMIN;

import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import com.dataagent.model.git.GitChangeSet;
import com.dataagent.model.git.GitChangeSet.FileChange;
import com.dataagent.persistence.entity.GitFileChangeEntity;
import com.dataagent.persistence.service.ChatSessionService;
import com.dataagent.persistence.service.GitChangeSetService;
import com.dataagent.persistence.service.GitChangeSetStore;
import com.dataagent.persistence.service.GitFileChangeService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.dao.DataIntegrityViolationException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GitChangeSetStoreIT {
    @RegisterExtension
    final PostgresTestDatabase database = new PostgresTestDatabase();

    @Test
    void concurrentFirstSavesKeepOneCompleteDraft() throws Exception {
        try (ConfigurableApplicationContext app = database.startApp()) {
            app.getBean(ChatSessionService.class).createIfAbsent(ADMIN, "editing", "并发创建草稿");
            GitChangeSetStore store = app.getBean(GitChangeSetStore.class);
            CyclicBarrier start = new CyclicBarrier(2);
            ExecutorService writers = Executors.newFixedThreadPool(2);
            try {
                Future<GitChangeSet> first = writers.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    return saveDraft(store, "first");
                });
                Future<GitChangeSet> second = writers.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    return saveDraft(store, "second");
                });
                GitChangeSet a = first.get(10, TimeUnit.SECONDS);
                GitChangeSet b = second.get(10, TimeUnit.SECONDS);
                assertThat(store.find(ADMIN, "editing").orElseThrow()).isIn(a, b);
                store.delete(ADMIN, "editing");
                assertThat(store.find(ADMIN, "editing")).isEmpty();
                GitChangeSet replacement = saveDraft(store, "replacement");
                assertThat(store.find(ADMIN, "editing")).contains(replacement);
            } finally {
                writers.shutdownNow();
            }
        }
    }

    private GitChangeSet saveDraft(GitChangeSetStore store, String id) {
        GitChangeSet draft = new GitChangeSet();
        draft.setId(id);
        draft.setSessionId("editing");
        draft.setRepository("team/docs");
        draft.setBranch("main");
        draft.setBaseCommitSha("a".repeat(40));
        draft.getFiles().put(id, new FileChange(null, null, id));
        store.save(ADMIN, draft);
        return draft;
    }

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
        try (ConfigurableApplicationContext app = database.startApp()) {
            app.getBean(ChatSessionService.class).createIfAbsent(ADMIN, "editing", "修改代码");
            app.getBean(GitChangeSetStore.class).save(ADMIN, draft);
            TestSqlMapper sql = app.getBean(TestSqlMapper.class);
            assertThat(sql.selectTableColumns("git_change_set"))
                    .contains("change_set_id", "repository", "branch", "base_commit_sha", "status", "commit_message", "committed_sha", "commit_url")
                    .doesNotContain("state_data");
            GitFileChangeEntity savedFile = app.getBean(GitFileChangeService.class).lambdaQuery()
                    .eq(GitFileChangeEntity::getPath, "中文.txt")
                    .one();
            assertThat(savedFile.getOriginalContent()).isEqualTo("原文\r\n");
        }
        try (ConfigurableApplicationContext app = database.startApp()) {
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
            TestSqlMapper sql = app.getBean(TestSqlMapper.class);
            assertThat(app.getBean(GitFileChangeService.class).count()).isEqualTo(2L);
            assertThat(sql.selectBoolean("SELECT is_deleted AND deleted_at IS NOT NULL FROM git_file_change WHERE path='empty.txt'"))
                    .isTrue();
            draft.setStatus(GitChangeSet.Status.SUBMITTING);
            draft.setCommitMessage("update\n\nAgent-Change-Set: " + draft.getId());
            store.save(ADMIN, draft);
        }
        try (ConfigurableApplicationContext app = database.startApp()) {
            GitChangeSetStore store = app.getBean(GitChangeSetStore.class);
            assertThat(store.find(ADMIN, "editing").orElseThrow()).isEqualTo(draft);
            draft.setStatus(GitChangeSet.Status.COMMITTED);
            draft.setCommittedSha("d".repeat(40));
            draft.setCommitUrl("https://git.example/commit/" + draft.getCommittedSha());
            store.save(ADMIN, draft);
            assertThat(store.find(ADMIN, "editing").orElseThrow()).isEqualTo(draft);
            assertThat(app.getBean(GitChangeSetService.class).count()).isOne();
            draft.setStatus(GitChangeSet.Status.DRAFT);
            draft.setCommitMessage(null);
            draft.setCommittedSha(null);
            draft.setCommitUrl(null);
            draft.getFiles().clear();
            store.save(ADMIN, draft);
            assertThat(store.find(ADMIN, "editing").orElseThrow()).isEqualTo(draft);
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
            assertThat(app.getBean(GitFileChangeService.class).count()).isZero();
        }
    }
}
