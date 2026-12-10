package com.dataagent.app.account;

import com.dataagent.model.account.AccountFailure;
import com.dataagent.model.persistence.ConversationRunStatus;

import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration;
import com.dataagent.app.persistence.PostgresTestDatabase;
import com.dataagent.app.persistence.TestSqlMapper;
import com.dataagent.persistence.UuidTypeHandler;
import com.dataagent.model.git.GitChangeSet;
import com.dataagent.persistence.entity.UserRepositoryConfigEntity;
import com.dataagent.persistence.mapper.UserAccountMapper;
import com.dataagent.persistence.service.ChatRunService;
import com.dataagent.persistence.service.ChatSessionService;
import com.dataagent.persistence.service.GitChangeSetService;
import com.dataagent.persistence.service.GitChangeSetStore;
import com.dataagent.persistence.service.GitFileChangeService;
import com.dataagent.persistence.service.UserAccountService;
import com.dataagent.persistence.service.UserRepositoryConfigService;
import com.dataagent.tool.git.GiteaClient;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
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
    @MapperScan(basePackageClasses = {UserAccountMapper.class, TestSqlMapper.class})
    @EnableTransactionManagement(proxyTargetClass = true)
    static class Transactions { }

    @Test
    void registrationsCredentialsAndConfigConflictsRemainAccountScoped() {
        try (AccountDatabase fixture = new AccountDatabase(database.dataSource())) {
            AccountService service = fixture.service;
            AccountService.Identity alice = service.register(" Alice ", " pass ");
            AccountService.Identity bob = service.register("Bob", "pass");
            assertThat(alice.username()).isEqualTo("alice");
            String hash = fixture.accounts.getById(alice.userId()).getPasswordHash();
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
            fixture.sessions.createIfAbsent(alice.userId(), "alice-chat", "Alice title");
            fixture.sessions.createIfAbsent(bob.userId(), "bob-chat", "Bob title");
            fixture.insertChangeSet(alice.userId(), "alice-chat", "a", GitChangeSet.Status.DRAFT);
            fixture.insertChangeSet(bob.userId(), "bob-chat", "b", GitChangeSet.Status.SUBMITTING);
            assertThat(service.blockers(alice.userId())).extracting(AccountService.Blocker::sessionId).containsExactly("alice-chat");
            assertFailure(() -> service.saveConfiguration(alice.userId(), "org/other", "new", 1), "PENDING_GIT_CHANGES");
            service.saveConfiguration(alice.userId(), "org/repo", "replacement", 1);
            assertThat(service.configuration(alice.userId()).configVersion()).isEqualTo(2);
            assertFailure(() -> service.discardDraft(alice.userId(), "bob-chat"), "NOT_FOUND");
            assertFailure(() -> service.discardDraft(bob.userId(), "bob-chat"), "COMMIT_PENDING");
            fixture.runs.create(alice.userId(), "run", "alice-chat");
            assertFailure(() -> service.saveConfiguration(alice.userId(), "org/repo", "running", 2), "ACCOUNT_HAS_ACTIVE_RUN");
            assertFailure(() -> service.discardDraft(alice.userId(), "alice-chat"), "ACCOUNT_HAS_ACTIVE_RUN");
            assertThat(service.configuration(alice.userId()).configVersion()).isEqualTo(2);
            assertThat(service.toolContext(alice.userId()).token()).isEqualTo("replacement");
            fixture.runs.finish(alice.userId(), "run", ConversationRunStatus.COMPLETED, null);
            service.discardDraft(alice.userId(), "alice-chat");
            assertThat(service.blockers(alice.userId())).isEmpty();
            service.saveConfiguration(alice.userId(), "org/other", "other", 2);
            String cipher = fixture.configurations.getById(alice.userId()).getGiteaTokenCiphertext();
            assertThat(cipher).doesNotContain("other");
            fixture.configurations.lambdaUpdate()
                    .eq(UserRepositoryConfigEntity::getUserId, bob.userId())
                    .set(UserRepositoryConfigEntity::getGiteaTokenCiphertext, cipher)
                    .update();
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
            assertThat(fixture.configurations.getById(alice.userId()).getPlatformTokenCiphertext())
                    .doesNotContain("platform-two");
        }
    }

    @Test
    void malformedTokensAreRejectedWithoutChangingStoredCredentials() {
        try (AccountDatabase fixture = new AccountDatabase(database.dataSource())) {
            AccountService service = fixture.service;
            AccountService.Identity alice = service.register("alice", "pass");
            service.saveConfiguration(alice.userId(), "org/repo", "original-token", 0);
            String originalCiphertext = fixture.configurations.getById(alice.userId()).getGiteaTokenCiphertext();
            for (String invalidToken : List.of("private\ncredential", "private密钥", "private\u0007credential",
                    "private\tcredential", "private\u007fcredential")) {
                assertThatThrownBy(() -> service.saveConfiguration(alice.userId(), "org/repo", invalidToken, 1))
                        .isInstanceOfSatisfying(AccountFailure.class, failure -> {
                            assertThat(failure.status()).isEqualTo(400);
                            assertThat(failure.code()).isEqualTo("INVALID_REQUEST");
                            assertThat(failure.getMessage()).doesNotContain(invalidToken, "private", "credential");
                        });
                assertThat(service.configuration(alice.userId()).configVersion()).isEqualTo(1);
                assertThat(fixture.configurations.getById(alice.userId()).getGiteaTokenCiphertext())
                        .isEqualTo(originalCiphertext);
                assertThat(service.toolContext(alice.userId()).token()).isEqualTo("original-token");
            }
        }
    }

    @Test
    void configWaitsForRunAdmissionWhileAnotherAccountCanSave() throws Exception {
        try (AccountDatabase fixture = new AccountDatabase(database.dataSource())) {
            AccountService service = fixture.service;
            AccountService.Identity alice = service.register("alice", "pass");
            AccountService.Identity bob = service.register("bob", "pass");
            service.saveConfiguration(alice.userId(), "org/repo", "original-token", 0);
            fixture.sessions.createIfAbsent(alice.userId(), "active", "Active run");
            TransactionTemplate transaction = new TransactionTemplate(fixture.app.getBean(DataSourceTransactionManager.class));
            CountDownLatch runInserted = new CountDownLatch(1);
            CountDownLatch allowCommit = new CountDownLatch(1);
            ExecutorService executor = Executors.newFixedThreadPool(3);
            try {
                Future<?> admission = executor.submit(() -> transaction.executeWithoutResult(status -> {
                    service.lock(alice.userId());
                    fixture.runs.create(alice.userId(), "run", "active");
                    runInserted.countDown();
                    try {
                        if (!allowCommit.await(10, TimeUnit.SECONDS)) throw new AssertionError("未收到提交信号");
                    } catch (InterruptedException exception) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(exception);
                    }
                }));
                assertThat(runInserted.await(5, TimeUnit.SECONDS)).isTrue();
                Future<AccountService.RepositoryConfiguration> update = executor.submit(() -> service.saveConfiguration(
                        alice.userId(), "org/repo", "must-not-save", 1));
                // 等待配置事务确实阻塞在账号行锁上，再允许入场事务提交。
                await().atMost(Duration.ofSeconds(5)).until(fixture.sql::hasBlockedAccountLock);
                Future<AccountService.RepositoryConfiguration> independent = executor.submit(() -> service.saveConfiguration(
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
        private final AccountService service;
        private final UserAccountService accounts;
        private final UserRepositoryConfigService configurations;
        private final ChatSessionService sessions;
        private final ChatRunService runs;
        private final GitChangeSetStore changeSets;
        private final TestSqlMapper sql;

        private AccountDatabase(javax.sql.DataSource source) {
            Flyway.configure().dataSource(source).locations("classpath:db/migration")
                    .placeholders(Map.of("bootstrapAdminPasswordHash", PostgresTestDatabase.TEST_HASH)).load().migrate();
            GiteaClient gitea = mock(GiteaClient.class);
            when(gitea.repositoryName(anyString())).thenAnswer(call -> call.getArgument(0));
            app.register(Transactions.class, MybatisPlusAutoConfiguration.class, UuidTypeHandler.class,
                    UserAccountService.class, UserRepositoryConfigService.class, ChatSessionService.class,
                    ChatRunService.class, GitFileChangeService.class, GitChangeSetService.class, GitChangeSetStore.class);
            app.registerBean(javax.sql.DataSource.class, () -> source);
            app.registerBean(DataSourceTransactionManager.class, () -> new DataSourceTransactionManager(source));
            app.registerBean(BCryptPasswordEncoder.class, () -> encoder);
            app.registerBean(TokenCipher.class, () -> new TokenCipher(Base64.getEncoder().encodeToString(new byte[32])));
            app.registerBean(GiteaClient.class, () -> gitea);
            app.register(AccountService.class);
            app.refresh();
            service = app.getBean(AccountService.class);
            accounts = app.getBean(UserAccountService.class);
            configurations = app.getBean(UserRepositoryConfigService.class);
            sessions = app.getBean(ChatSessionService.class);
            runs = app.getBean(ChatRunService.class);
            changeSets = app.getBean(GitChangeSetStore.class);
            sql = app.getBean(TestSqlMapper.class);
        }

        private void insertChangeSet(UUID userId, String sessionId, String changeSetId, GitChangeSet.Status status) {
            GitChangeSet changeSet = new GitChangeSet();
            changeSet.setSessionId(sessionId);
            changeSet.setId(changeSetId);
            changeSet.setRepository("org/repo");
            changeSet.setBranch("main");
            changeSet.setBaseCommitSha("abc");
            changeSet.setStatus(status);
            changeSets.save(userId, changeSet);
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
