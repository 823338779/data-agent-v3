package com.dataagent.app.account;

import com.dataagent.model.account.AccountException;
import com.dataagent.model.account.AccountToolContext;

import com.dataagent.persistence.entity.ChatRunEntity;
import com.dataagent.persistence.entity.GitChangeSetEntity;
import com.dataagent.persistence.entity.UserRepositoryConfigEntity;
import com.dataagent.persistence.service.ChatRunPersistenceService;
import com.dataagent.persistence.service.ChatSessionPersistenceService;
import com.dataagent.persistence.service.GitChangeSetPersistenceService;
import com.dataagent.persistence.service.UserAccountPersistenceService;
import com.dataagent.persistence.service.UserRepositoryConfigPersistenceService;
import com.dataagent.tool.git.GiteaClient;
import com.dataagent.tool.git.GitRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** 账号配置变更与运行入场共用用户行锁，凭据仅供本轮工具读取。 */
@Service
@RequiredArgsConstructor
public class AccountService {
    public record Identity(UUID userId, String username) { }
    public record RepositoryConfiguration(String repository, boolean tokenConfigured, boolean platformTokenConfigured, long configVersion,
                                           Instant updatedAt) { }
    public record Blocker(String sessionId, String title, String repository, String status) { }

    private final UserAccountPersistenceService userAccountPersistenceService;
    private final UserRepositoryConfigPersistenceService repositoryConfigPersistenceService;
    private final ChatSessionPersistenceService chatSessionPersistenceService;
    private final ChatRunPersistenceService chatRunPersistenceService;
    private final GitChangeSetPersistenceService gitChangeSetPersistenceService;
    private final PasswordEncoder passwords;
    private final TokenCipher cipher;
    private final GiteaClient gitea;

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
            userAccountPersistenceService.create(userId, normalized, passwords.encode(password));
        } catch (DuplicateKeyException exception) {
            throw new AccountException(409, "USERNAME_TAKEN", "用户名已被使用。");
        }
        repositoryConfigPersistenceService.create(userId);
        return new Identity(userId, normalized);
    }

    public static String normalizeUsername(String username) {
        return username == null ? "" : username.strip().toLowerCase(Locale.ROOT);
    }

    /** 调用方必须先开启短事务，再锁账号、读取配置并登记运行。 */
    @Transactional(propagation = Propagation.MANDATORY)
    public void lock(UUID userId) {
        if (!userAccountPersistenceService.lock(userId)) throw notFound();
    }

    public RepositoryConfiguration configuration(UUID userId) {
        UserRepositoryConfigEntity stored = storedConfiguration(userId);
        return new RepositoryConfiguration(stored.getMetricStoreRepository(), stored.getGiteaTokenCiphertext() != null,
                stored.getPlatformTokenCiphertext() != null, stored.getConfigVersion(), stored.getUpdatedAt());
    }

    /** 仅在执行指标查询时解密当前账号的平台令牌。 */
    public String platformToken(UUID userId) {
        String ciphertext = storedConfiguration(userId).getPlatformTokenCiphertext();
        if (ciphertext == null) {
            throw new AccountException(400, "PLATFORM_TOKEN_REQUIRED", "请先在账号设置中保存指标平台登录令牌。");
        }
        return cipher.decrypt(userId, ciphertext);
    }

    @Transactional
    public RepositoryConfiguration savePlatformToken(UUID userId, String token, long expectedVersion) {
        if (token == null || !token.matches("[!-~]+")) throw invalid("平台令牌须为非空的可见 ASCII 字符。");
        lock(userId);
        checkVersion(storedConfiguration(userId), expectedVersion);
        repositoryConfigPersistenceService.updatePlatformToken(userId, cipher.encrypt(userId, token));
        return configuration(userId);
    }

    public AccountToolContext toolContext(UUID userId) {
        UserRepositoryConfigEntity stored = storedConfiguration(userId);
        String token = null;
        String error = null;
        if (stored.getGiteaTokenCiphertext() != null) {
            try {
                token = cipher.decrypt(userId, stored.getGiteaTokenCiphertext());
            } catch (AccountException failure) {
                error = failure.getMessage();
            }
        }
        return new AccountToolContext(userId, stored.getMetricStoreRepository(), token, stored.getConfigVersion(), error);
    }

    @Transactional
    public RepositoryConfiguration saveConfiguration(UUID userId, String repository, String token,
                                                     long expectedVersion) {
        if (repository == null || repository.isBlank()) throw invalid("请提供仓库地址。");
        String normalized;
        try {
            normalized = gitea.repositoryName(repository);
        } catch (GitRepository.GitRepositoryException failure) {
            throw invalid("仓库地址须为 owner/repo 或当前 Gitea 实例的仓库 URL。");
        }
        if (token != null && !GiteaClient.validToken(token)) {
            throw invalid("token 格式无效，只能包含非空的可见 ASCII 字符；保留现有 token 请省略该字段。");
        }
        lock(userId);
        UserRepositoryConfigEntity current = storedConfiguration(userId);
        checkVersion(current, expectedVersion);
        List<Blocker> blockers = blockers(userId);
        if (blockers.stream().anyMatch(item -> "RUNNING".equals(item.status()))) {
            throw new RepositoryConfigurationBlockedException("ACCOUNT_HAS_ACTIVE_RUN", "请等待当前账号的运行结束。", blockers);
        }
        boolean changingRepository = !Objects.equals(current.getMetricStoreRepository(), normalized);
        if (changingRepository && !blockers.isEmpty()) {
            throw new RepositoryConfigurationBlockedException("PENDING_GIT_CHANGES", "更换仓库前请先处理草稿或确认提交结果。", blockers);
        }
        if (token == null && (changingRepository || current.getGiteaTokenCiphertext() == null)) {
            throw invalid("首次配置或更换仓库时必须提供 token。");
        }
        String ciphertext = token == null ? current.getGiteaTokenCiphertext() : cipher.encrypt(userId, token);
        repositoryConfigPersistenceService.updateConfiguration(userId, normalized, ciphertext, expectedVersion);
        return configuration(userId);
    }

    public List<Blocker> blockers(UUID userId) {
        List<ChatRunEntity> activeRuns = chatRunPersistenceService.activeForUser(userId);
        List<GitChangeSetEntity> pendingChanges = gitChangeSetPersistenceService.pendingForUser(userId);
        Set<String> sessionIds = new HashSet<>();
        activeRuns.forEach(run -> sessionIds.add(run.getSessionId()));
        pendingChanges.forEach(change -> sessionIds.add(change.getSessionId()));
        if (sessionIds.isEmpty()) return List.of();
        Map<String, String> titles = chatSessionPersistenceService.titlesBySessionIds(userId, sessionIds);
        List<Blocker> result = new ArrayList<>();
        for (ChatRunEntity run : activeRuns) {
            String title = titles.get(run.getSessionId());
            if (title != null) {
                result.add(new Blocker(run.getSessionId(), title, null, run.getRunStatus()));
            }
        }
        for (GitChangeSetEntity change : pendingChanges) {
            String title = titles.get(change.getSessionId());
            if (title != null) {
                result.add(new Blocker(change.getSessionId(), title, change.getRepositoryName(), change.getStatus()));
            }
        }
        result.sort(Comparator.comparing(Blocker::sessionId).thenComparing(Blocker::status));
        return List.copyOf(result);
    }

    @Transactional
    public void discardDraft(UUID userId, String sessionId) {
        lock(userId);
        if (!chatSessionPersistenceService.lock(userId, sessionId)) throw notFound();
        if (chatRunPersistenceService.hasActive(userId, sessionId)) {
            throw new AccountException(409, "ACCOUNT_HAS_ACTIVE_RUN", "请等待当前会话运行结束。");
        }
        GitChangeSetEntity changeSet = gitChangeSetPersistenceService.find(userId, sessionId);
        if (changeSet == null) throw notFound();
        if ("SUBMITTING".equals(changeSet.getStatus())) {
            throw new AccountException(409, "COMMIT_PENDING", "提交结果尚待确认，不能放弃修改集。");
        }
        if (!"DRAFT".equals(changeSet.getStatus())) throw notFound();
        gitChangeSetPersistenceService.deleteDraft(userId, sessionId);
    }

    private UserRepositoryConfigEntity storedConfiguration(UUID userId) {
        UserRepositoryConfigEntity configuration = repositoryConfigPersistenceService.getById(userId);
        if (configuration == null) throw notFound();
        return configuration;
    }

    private static void checkVersion(UserRepositoryConfigEntity current, long expectedVersion) {
        if (expectedVersion != current.getConfigVersion()) {
            throw new AccountException(409, "CONFIG_VERSION_CONFLICT", "配置已更新，请刷新后重新提交。");
        }
    }

    private static AccountException invalid(String message) { return new AccountException(400, "INVALID_REQUEST", message); }
    private static AccountException notFound() { return new AccountException(404, "NOT_FOUND", "未找到请求的资源。"); }

    static final class RepositoryConfigurationBlockedException extends AccountException {
        private final List<Blocker> blockers;

        RepositoryConfigurationBlockedException(String code, String message, List<Blocker> blockers) {
            super(409, code, message);
            this.blockers = List.copyOf(blockers);
        }

        List<Blocker> blockers() { return blockers; }
    }
}
