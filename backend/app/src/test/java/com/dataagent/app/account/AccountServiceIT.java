package com.dataagent.app.account;

import com.dataagent.model.account.AccountFailure;

import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration;
import com.dataagent.app.persistence.PostgresTestDatabase;
import com.dataagent.persistence.UuidTypeHandler;
import com.dataagent.persistence.mapper.UserAccountMapper;
import com.dataagent.persistence.service.ChatRunService;
import com.dataagent.persistence.service.ChatSessionService;
import com.dataagent.tool.git.GiteaClient;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.awaitility.Awaitility.await;

class AccountServiceIT {
    @RegisterExtension
    final PostgresTestDatabase database = new PostgresTestDatabase();

    @TestConfiguration
    @MapperScan(basePackageClasses = UserAccountMapper.class)
    @EnableTransactionManagement(proxyTargetClass = true)
    static class Transactions { }

    @Test
    void registrationsCredentialsAndConfigConflictsRemainAccountScoped() {
        try (AccountDatabase fixture = new AccountDatabase(database.dataSource())) {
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
            jdbc.update("INSERT INTO chat_session(user_id,session_id,title) VALUES (?, 'alice-chat', 'Alice title'), (?, 'bob-chat', 'Bob title')", alice.userId(), bob.userId());
            jdbc.update("INSERT INTO git_change_set(user_id,session_id,change_set_id,repository,branch,base_commit_sha,status) VALUES (?, 'alice-chat', 'a', 'org/repo', 'main', 'abc', 'DRAFT'), (?, 'bob-chat', 'b', 'org/repo', 'main', 'abc', 'SUBMITTING')", alice.userId(), bob.userId());
            assertThat(service.blockers(alice.userId())).extracting(AccountService.Blocker::sessionId).containsExactly("alice-chat");
            assertFailure(() -> service.saveConfiguration(alice.userId(), "org/other", "new", 1), "PENDING_GIT_CHANGES");
            service.saveConfiguration(alice.userId(), "org/repo", "replacement", 1);
            assertThat(service.configuration(alice.userId()).configVersion()).isEqualTo(2);
            assertFailure(() -> service.discardDraft(alice.userId(), "bob-chat"), "NOT_FOUND");
            assertFailure(() -> service.discardDraft(bob.userId(), "bob-chat"), "COMMIT_PENDING");
            jdbc.update("INSERT INTO chat_run(run_id,user_id,session_id,status) VALUES ('run', ?, 'alice-chat', 'RUNNING')", alice.userId());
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
    void platformTokenIsIndependentOfGitAndScopedToItsOwner() {
        try (AccountDatabase fixture = new AccountDatabase(database.dataSource())) {
            AccountService service = fixture.service;
            AccountService.Identity alice = service.register("alice", "pass");
            AccountService.Identity bob = service.register("bob", "pass");
            service.savePlatformToken(alice.userId(), "platform-one", 0);
            assertThat(service.configuration(alice.userId()).platformTokenConfigured()).isTrue();
            assertThat(service.configuration(alice.userId()).tokenConfigured()).isFalse();
            assertFailure(() -> service.platformToken(bob.userId()), "PLATFORM_TOKEN_REQUIRED");
            assertFailure(() -> service.savePlatformToken(alice.userId(), "stale", 0), "CONFIG_VERSION_CONFLICT");
            service.saveConfiguration(alice.userId(), "org/repo", "git-token", 1);
            service.savePlatformToken(alice.userId(), "platform-two", 2);
            assertThat(service.platformToken(alice.userId())).isEqualTo("platform-two");
            assertThat(service.toolContext(alice.userId()).token()).isEqualTo("git-token");
            assertThat(fixture.jdbc.queryForObject(
                    "SELECT platform_token_ciphertext FROM user_repository_config WHERE user_id=?",
                    String.class, alice.userId())).doesNotContain("platform-two");
        }
    }

    @Test
    void malformedTokensAreRejectedWithoutChangingStoredCredentials() {
        try (AccountDatabase fixture = new AccountDatabase(database.dataSource())) {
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
        try (AccountDatabase fixture = new AccountDatabase(database.dataSource())) {
            AccountService service = fixture.service;
            JdbcTemplate jdbc = fixture.jdbc;
            var alice = service.register("alice", "pass");
            var bob = service.register("bob", "pass");
            service.saveConfiguration(alice.userId(), "org/repo", "original-token", 0);
            jdbc.update("INSERT INTO chat_session(user_id,session_id,title) VALUES (?, 'active', 'Active run')", alice.userId());
            var transaction = new TransactionTemplate(fixture.app.getBean(DataSourceTransactionManager.class));
            var runInserted = new CountDownLatch(1);
            var allowCommit = new CountDownLatch(1);
            var executor = Executors.newFixedThreadPool(3);
            try {
                var admission = executor.submit(() -> transaction.executeWithoutResult(status -> {
                    service.lock(alice.userId());
                    jdbc.update("INSERT INTO chat_run(run_id,user_id,session_id,status) VALUES ('run', ?, 'active', 'RUNNING')", alice.userId());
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
                // 等待配置事务确实阻塞在账号行锁上，再允许入场事务提交。
                await().atMost(Duration.ofSeconds(5)).until(() -> Boolean.TRUE.equals(jdbc.queryForObject("""
                        SELECT EXISTS (SELECT 1 FROM pg_stat_activity
                        WHERE cardinality(pg_blocking_pids(pid)) > 0 AND query LIKE 'SELECT user_id FROM user_account%')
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
        private final AnnotationConfigApplicationContext app = new AnnotationConfigApplicationContext();
        private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder(4);
        private final JdbcTemplate jdbc;
        private final AccountService service;

        private AccountDatabase(javax.sql.DataSource source) {
            Flyway.configure().dataSource(source).locations("classpath:db/migration")
                    .placeholders(Map.of("bootstrapAdminPasswordHash", PostgresTestDatabase.TEST_HASH)).load().migrate();
            jdbc = new JdbcTemplate(source);
            GiteaClient gitea = mock(GiteaClient.class);
            when(gitea.repositoryName(anyString())).thenAnswer(call -> call.getArgument(0));
            app.register(Transactions.class, MybatisPlusAutoConfiguration.class, UuidTypeHandler.class,
                    ChatSessionService.class, ChatRunService.class);
            app.registerBean(javax.sql.DataSource.class, () -> source);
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
        }
    }

    private static void assertFailure(Runnable action, String code) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(AccountFailure.class,
                failure -> assertThat(failure.code()).isEqualTo(code));
    }
}
