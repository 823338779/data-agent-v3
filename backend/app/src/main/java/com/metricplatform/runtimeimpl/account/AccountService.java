package com.metricplatform.runtimeimpl.account;

import com.metricplatform.runtimeimpl.tool.git.GiteaClient;
import com.metricplatform.runtimeimpl.tool.git.GitRepository;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

/** 账号配置变更与运行入场共用用户行锁，凭据仅供本轮工具读取。 */
@Service
public class AccountService {
    public record Identity(UUID userId, String username) { }
    public record RepositoryConfiguration(String repository, boolean tokenConfigured, long configVersion,
                                           Instant updatedAt) { }
    public record Blocker(String sessionId, String title, String repository, String status) { }
    private record StoredConfiguration(String repository, String ciphertext, long version, Instant updatedAt) { }

    private final JdbcTemplate jdbc;
    private final PasswordEncoder passwords;
    private final TokenCipher cipher;
    private final GiteaClient gitea;

    public AccountService(JdbcTemplate jdbc, PasswordEncoder passwords, TokenCipher cipher, GiteaClient gitea) {
        this.jdbc = jdbc;
        this.passwords = passwords;
        this.cipher = cipher;
        this.gitea = gitea;
    }

    @Transactional
    public Identity register(String username, String password) {
        String normalized = normalizeUsername(username);
        if (!normalized.matches("[a-z0-9_.-]{3,64}")) {
            throw invalid("用户名须为 3–64 位字母、数字、下划线、点或短横线。");
        }
        int bytes = password == null ? 0 : password.getBytes(StandardCharsets.UTF_8).length;
        if (bytes < 4 || bytes > 72) throw invalid("密码须为 4–72 个 UTF-8 字节。");
        UUID userId = UUID.randomUUID();
        try {
            jdbc.update("""
                    INSERT INTO user_account(user_id, username, password_hash, created_at, updated_at)
                    VALUES (?, ?, ?, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
                    """, userId, normalized, passwords.encode(password));
        } catch (DuplicateKeyException exception) {
            throw new AccountFailure(409, "USERNAME_TAKEN", "用户名已被使用。");
        }
        jdbc.update("""
                INSERT INTO user_repository_config(user_id, config_version, updated_at)
                VALUES (?, 0, CURRENT_TIMESTAMP)
                """, userId);
        return new Identity(userId, normalized);
    }

    public static String normalizeUsername(String username) {
        return username == null ? "" : username.strip().toLowerCase(Locale.ROOT);
    }

    /** 调用方必须先开启短事务，再锁账号、读取配置并登记运行。 */
    @Transactional(propagation = Propagation.MANDATORY)
    public void lock(UUID userId) {
        List<UUID> found = jdbc.query("SELECT user_id FROM user_account WHERE user_id = ? FOR UPDATE",
                (row, index) -> row.getObject("user_id", UUID.class), userId);
        if (found.isEmpty()) throw notFound();
    }

    public RepositoryConfiguration configuration(UUID userId) {
        StoredConfiguration stored = storedConfiguration(userId);
        return new RepositoryConfiguration(stored.repository(), stored.ciphertext() != null,
                stored.version(), stored.updatedAt());
    }

    public AccountToolContext toolContext(UUID userId) {
        StoredConfiguration stored = storedConfiguration(userId);
        String token = null;
        String error = null;
        if (stored.ciphertext() != null) {
            try {
                token = cipher.decrypt(userId, stored.ciphertext());
            } catch (AccountFailure failure) {
                error = failure.getMessage();
            }
        }
        return new AccountToolContext(userId, stored.repository(), token, stored.version(), error);
    }

    @Transactional
    public RepositoryConfiguration saveConfiguration(UUID userId, String repository, String token,
                                                     long expectedVersion) {
        if (repository == null || repository.isBlank()) throw invalid("请提供仓库地址。");
        String normalized;
        try {
            normalized = gitea.repositoryName(repository);
        } catch (GitRepository.Failure failure) {
            throw invalid("仓库地址须为 owner/repo 或当前 Gitea 实例的仓库 URL。");
        }
        if (token != null && !GiteaClient.validToken(token)) {
            throw invalid("token 格式无效，只能包含非空的可见 ASCII 字符；保留现有 token 请省略该字段。");
        }
        lock(userId);
        StoredConfiguration current = storedConfiguration(userId);
        if (expectedVersion != current.version()) {
            throw new AccountFailure(409, "CONFIG_VERSION_CONFLICT", "配置已更新，请刷新后重新提交。");
        }
        List<Blocker> blockers = blockers(userId);
        if (blockers.stream().anyMatch(item -> "RUNNING".equals(item.status()))) {
            throw new ConfigurationBlocked("ACCOUNT_HAS_ACTIVE_RUN", "请等待当前账号的运行结束。", blockers);
        }
        boolean changingRepository = !Objects.equals(current.repository(), normalized);
        if (changingRepository && !blockers.isEmpty()) {
            throw new ConfigurationBlocked("PENDING_GIT_CHANGES", "更换仓库前请先处理草稿或确认提交结果。", blockers);
        }
        if (token == null && (changingRepository || current.ciphertext() == null)) {
            throw invalid("首次配置或更换仓库时必须提供 token。");
        }
        String ciphertext = token == null ? current.ciphertext() : cipher.encrypt(userId, token);
        jdbc.update("""
                UPDATE user_repository_config
                SET metric_store_repository = ?, gitea_token_ciphertext = ?,
                    config_version = config_version + 1, updated_at = CURRENT_TIMESTAMP
                WHERE user_id = ? AND config_version = ?
                """, normalized, ciphertext, userId, expectedVersion);
        return configuration(userId);
    }

    public List<Blocker> blockers(UUID userId) {
        return jdbc.query("""
                SELECT r.session_id, s.title, CAST(NULL AS VARCHAR) AS repository, r.status
                FROM chat_run r JOIN chat_session s ON s.user_id = r.user_id AND s.session_id = r.session_id
                WHERE r.user_id = ? AND r.status = 'RUNNING'
                UNION ALL
                SELECT g.session_id, s.title, g.repository, g.status
                FROM git_change_set g JOIN chat_session s ON s.user_id = g.user_id AND s.session_id = g.session_id
                WHERE g.user_id = ? AND g.status IN ('DRAFT', 'SUBMITTING')
                ORDER BY session_id, status
                """, (row, index) -> new Blocker(row.getString("session_id"), row.getString("title"),
                row.getString("repository"), row.getString("status")), userId, userId);
    }

    @Transactional
    public void discardDraft(UUID userId, String sessionId) {
        lock(userId);
        List<String> sessions = jdbc.queryForList("""
                SELECT session_id FROM chat_session WHERE user_id = ? AND session_id = ? FOR UPDATE
                """, String.class, userId, sessionId);
        if (sessions.isEmpty()) throw notFound();
        boolean running = Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM chat_run WHERE user_id = ? AND session_id = ? AND status = 'RUNNING')
                """, Boolean.class, userId, sessionId));
        if (running) throw new AccountFailure(409, "ACCOUNT_HAS_ACTIVE_RUN", "请等待当前会话运行结束。");
        List<String> states = jdbc.queryForList("""
                SELECT status FROM git_change_set WHERE user_id = ? AND session_id = ?
                """, String.class, userId, sessionId);
        if (states.isEmpty()) throw notFound();
        if ("SUBMITTING".equals(states.get(0))) {
            throw new AccountFailure(409, "COMMIT_PENDING", "提交结果尚待确认，不能放弃修改集。");
        }
        if (!"DRAFT".equals(states.get(0))) throw notFound();
        jdbc.update("DELETE FROM git_change_set WHERE user_id = ? AND session_id = ? AND status = 'DRAFT'",
                userId, sessionId);
    }

    private StoredConfiguration storedConfiguration(UUID userId) {
        List<StoredConfiguration> values = jdbc.query("""
                SELECT metric_store_repository, gitea_token_ciphertext, config_version, updated_at
                FROM user_repository_config WHERE user_id = ?
                """, (row, index) -> new StoredConfiguration(row.getString("metric_store_repository"),
                row.getString("gitea_token_ciphertext"), row.getLong("config_version"),
                row.getTimestamp("updated_at").toInstant()), userId);
        if (values.isEmpty()) throw notFound();
        return values.get(0);
    }

    private static AccountFailure invalid(String message) { return new AccountFailure(400, "INVALID_REQUEST", message); }
    private static AccountFailure notFound() { return new AccountFailure(404, "NOT_FOUND", "未找到请求的资源。"); }

    static final class ConfigurationBlocked extends AccountFailure {
        private final List<Blocker> blockers;

        ConfigurationBlocked(String code, String message, List<Blocker> blockers) {
            super(409, code, message);
            this.blockers = List.copyOf(blockers);
        }

        List<Blocker> blockers() { return blockers; }
    }
}
