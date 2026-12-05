package com.metricplatform.runtimeimpl.account;

import com.metricplatform.runtimeimpl.tool.git.GiteaClient;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.util.Base64;
import java.util.List;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.awaitility.Awaitility.await;

class AccountServiceIT {
    @Configuration
    @EnableTransactionManagement
    static class Transactions { }

    @Test
    void registrationsCredentialsAndConfigConflictsRemainAccountScoped() {
        try (AccountDatabase fixture = new AccountDatabase()) {
            JdbcTemplate jdbc = fixture.jdbc;
            AccountService service = fixture.service;
            var alice = service.register(" Alice ", " pass ");
            var bob = service.register("Bob", "pass");
            assertThat(alice.username()).isEqualTo("alice");
            String hash = jdbc.queryForObject("SELECT password_hash FROM user_account WHERE user_id=?", String.class, alice.userId());
            assertThat(hash).isNotEqualTo(" pass ");
            assertThat(fixture.encoder.matches(" pass ", hash)).isTrue();
            assertFailure(() -> service.register("ALICE", "pass"), "USERNAME_TAKEN");
            assertFailure(() -> service.register("invalid!", "pass"), "INVALID_REQUEST");
            assertFailure(() -> service.register("short", "abc"), "INVALID_REQUEST");
            assertFailure(() -> service.register("longpass", "密".repeat(25)), "INVALID_REQUEST");
            assertThat(service.configuration(alice.userId()).tokenConfigured()).isFalse();
            assertThat(service.toolContext(alice.userId()).token()).isNull();
            assertFailure(() -> service.saveConfiguration(alice.userId(), "org/repo", null, 0), "INVALID_REQUEST");
            service.saveConfiguration(alice.userId(), "org/repo", "alice-token", 0);
            service.saveConfiguration(bob.userId(), "org/repo", "bob-token", 0);
            assertThat(service.toolContext(alice.userId()).token()).isEqualTo("alice-token");
            assertThat(service.toolContext(bob.userId()).token()).isEqualTo("bob-token");
            assertFailure(() -> service.saveConfiguration(alice.userId(), "org/repo", "stale", 0), "CONFIG_VERSION_CONFLICT");
            assertFailure(() -> service.saveConfiguration(alice.userId(), "org/repo", "", 1), "INVALID_REQUEST");
            jdbc.update("INSERT INTO chat_session VALUES (?, 'alice-chat', 'Alice title'), (?, 'bob-chat', 'Bob title')", alice.userId(), bob.userId());
            jdbc.update("INSERT INTO git_change_set VALUES (?, 'alice-chat', 'org/repo', 'DRAFT'), (?, 'bob-chat', 'org/repo', 'SUBMITTING')", alice.userId(), bob.userId());
            assertThat(service.blockers(alice.userId())).extracting(AccountService.Blocker::sessionId).containsExactly("alice-chat");
            assertFailure(() -> service.saveConfiguration(alice.userId(), "org/other", "new", 1), "PENDING_GIT_CHANGES");
            service.saveConfiguration(alice.userId(), "org/repo", "replacement", 1);
            assertThat(service.configuration(alice.userId()).configVersion()).isEqualTo(2);
            assertFailure(() -> service.discardDraft(alice.userId(), "bob-chat"), "NOT_FOUND");
            assertFailure(() -> service.discardDraft(bob.userId(), "bob-chat"), "COMMIT_PENDING");
            jdbc.update("INSERT INTO chat_run VALUES (?, 'alice-chat', 'RUNNING')", alice.userId());
            assertFailure(() -> service.saveConfiguration(alice.userId(), "org/repo", "running", 2), "ACCOUNT_HAS_ACTIVE_RUN");
            assertFailure(() -> service.discardDraft(alice.userId(), "alice-chat"), "ACCOUNT_HAS_ACTIVE_RUN");
            assertThat(service.configuration(alice.userId()).configVersion()).isEqualTo(2);
            assertThat(service.toolContext(alice.userId()).token()).isEqualTo("replacement");
            jdbc.update("UPDATE chat_run SET status='COMPLETED' WHERE user_id=?", alice.userId());
            service.discardDraft(alice.userId(), "alice-chat");
            assertThat(service.blockers(alice.userId())).isEmpty();
            service.saveConfiguration(alice.userId(), "org/other", "other", 2);
            String cipher = jdbc.queryForObject("SELECT gitea_token_ciphertext FROM user_repository_config WHERE user_id=?", String.class, alice.userId());
            assertThat(cipher).doesNotContain("other");
            jdbc.update("UPDATE user_repository_config SET gitea_token_ciphertext=? WHERE user_id=?", cipher, bob.userId());
            assertThat(service.toolContext(bob.userId()).token()).isNull();
            assertThat(service.toolContext(bob.userId()).credentialError())
                    .isEqualTo("服务端凭据配置不可用，请联系管理员。").doesNotContain(cipher);
        }
    }

    @Test
    void malformedTokensAreRejectedWithoutChangingStoredCredentials() {
        try (AccountDatabase fixture = new AccountDatabase()) {
            AccountService service = fixture.service;
            var alice = service.register("alice", "pass");
            service.saveConfiguration(alice.userId(), "org/repo", "original-token", 0);
            String originalCiphertext = fixture.jdbc.queryForObject(
                    "SELECT gitea_token_ciphertext FROM user_repository_config WHERE user_id=?",
                    String.class, alice.userId());
            for (String invalidToken : List.of("private\ncredential", "private密钥", "private\u0007credential",
                    "private\tcredential", "private\u007fcredential")) {
                assertThatThrownBy(() -> service.saveConfiguration(alice.userId(), "org/repo", invalidToken, 1))
                        .isInstanceOfSatisfying(AccountFailure.class, failure -> {
                            assertThat(failure.status()).isEqualTo(400);
                            assertThat(failure.code()).isEqualTo("INVALID_REQUEST");
                            assertThat(failure.getMessage()).doesNotContain(invalidToken, "private", "credential");
                        });
                assertThat(service.configuration(alice.userId()).configVersion()).isEqualTo(1);
                assertThat(fixture.jdbc.queryForObject(
                        "SELECT gitea_token_ciphertext FROM user_repository_config WHERE user_id=?",
                        String.class, alice.userId())).isEqualTo(originalCiphertext);
                assertThat(service.toolContext(alice.userId()).token()).isEqualTo("original-token");
            }
        }
    }

    @Test
    void configWaitsForRunAdmissionWhileAnotherAccountCanSave() throws Exception {
        try (AccountDatabase fixture = new AccountDatabase()) {
            AccountService service = fixture.service;
            JdbcTemplate jdbc = fixture.jdbc;
            var alice = service.register("alice", "pass");
            var bob = service.register("bob", "pass");
            service.saveConfiguration(alice.userId(), "org/repo", "original-token", 0);
            jdbc.update("INSERT INTO chat_session VALUES (?, 'active', 'Active run')", alice.userId());
            var transaction = new TransactionTemplate(fixture.app.getBean(DataSourceTransactionManager.class));
            var runInserted = new CountDownLatch(1);
            var allowCommit = new CountDownLatch(1);
            var executor = Executors.newFixedThreadPool(3);
            try {
                var admission = executor.submit(() -> transaction.executeWithoutResult(status -> {
                    service.lock(alice.userId());
                    jdbc.update("INSERT INTO chat_run VALUES (?, 'active', 'RUNNING')", alice.userId());
                    runInserted.countDown();
                    try {
                        if (!allowCommit.await(10, TimeUnit.SECONDS)) throw new AssertionError("未收到提交信号");
                    } catch (InterruptedException exception) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(exception);
                    }
                }));
                assertThat(runInserted.await(5, TimeUnit.SECONDS)).isTrue();
                var update = executor.submit(() -> service.saveConfiguration(
                        alice.userId(), "org/repo", "must-not-save", 1));
                // 观察 PostgreSQL 的真实锁等待，确认更新已到达数据库后再释放入场事务。
                await().atMost(Duration.ofSeconds(5)).until(() -> Boolean.TRUE.equals(jdbc.queryForObject("""
                        SELECT EXISTS (SELECT 1 FROM pg_stat_activity
                        WHERE datname = current_database() AND wait_event_type = 'Lock'
                        AND query LIKE 'SELECT user_id FROM user_account%'
                        AND cardinality(pg_blocking_pids(pid)) > 0)
                        """, Boolean.class)));
                var independent = executor.submit(() -> service.saveConfiguration(
                        bob.userId(), "org/repo", "bob-token", 0));
                assertThat(independent.get(5, TimeUnit.SECONDS).configVersion()).isEqualTo(1);
                assertThat(update.isDone()).isFalse();
                allowCommit.countDown();
                admission.get(5, TimeUnit.SECONDS);
                assertThatThrownBy(() -> update.get(5, TimeUnit.SECONDS))
                        .isInstanceOf(ExecutionException.class)
                        .hasCauseInstanceOf(AccountFailure.class)
                        .satisfies(exception -> {
                            AccountFailure failure = (AccountFailure) exception.getCause();
                            assertThat(failure.status()).isEqualTo(409);
                            assertThat(failure.code()).isEqualTo("ACCOUNT_HAS_ACTIVE_RUN");
                        });
                assertThat(service.configuration(alice.userId()).configVersion()).isEqualTo(1);
                assertThat(service.toolContext(alice.userId()).token()).isEqualTo("original-token");
                assertThat(service.toolContext(bob.userId()).token()).isEqualTo("bob-token");
            } finally {
                allowCommit.countDown();
                executor.shutdownNow();
                assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
            }
        }
    }

    private static final class AccountDatabase implements AutoCloseable {
        private final PostgreSQLContainer db = new PostgreSQLContainer("postgres:16-alpine");
        private final AnnotationConfigApplicationContext app = new AnnotationConfigApplicationContext();
        private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder(4);
        private final JdbcTemplate jdbc;
        private final AccountService service;

        private AccountDatabase() {
            db.start();
            var source = new DriverManagerDataSource(db.getJdbcUrl(), db.getUsername(), db.getPassword());
            jdbc = new JdbcTemplate(source);
            jdbc.execute("CREATE TABLE user_account(user_id uuid PRIMARY KEY, username text UNIQUE, password_hash text, created_at timestamptz, updated_at timestamptz)");
            jdbc.execute("CREATE TABLE user_repository_config(user_id uuid PRIMARY KEY REFERENCES user_account, metric_store_repository text, gitea_token_ciphertext text, config_version bigint, updated_at timestamptz)");
            jdbc.execute("CREATE TABLE chat_session(user_id uuid, session_id text PRIMARY KEY, title text)");
            jdbc.execute("CREATE TABLE chat_run(user_id uuid, session_id text, status text)");
            jdbc.execute("CREATE TABLE git_change_set(user_id uuid, session_id text PRIMARY KEY, repository text, status text)");
            GiteaClient gitea = mock(GiteaClient.class);
            when(gitea.repositoryName(anyString())).thenAnswer(call -> call.getArgument(0));
            app.register(Transactions.class);
            app.registerBean(JdbcTemplate.class, () -> jdbc);
            app.registerBean(DataSourceTransactionManager.class, () -> new DataSourceTransactionManager(source));
            app.registerBean(BCryptPasswordEncoder.class, () -> encoder);
            app.registerBean(TokenCipher.class, () -> new TokenCipher(Base64.getEncoder().encodeToString(new byte[32])));
            app.registerBean(GiteaClient.class, () -> gitea);
            app.register(AccountService.class);
            app.refresh();
            service = app.getBean(AccountService.class);
        }

        @Override
        public void close() {
            app.close();
            db.close();
        }
    }

    private static void assertFailure(Runnable action, String code) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(AccountFailure.class,
                failure -> assertThat(failure.code()).isEqualTo(code));
    }
}
