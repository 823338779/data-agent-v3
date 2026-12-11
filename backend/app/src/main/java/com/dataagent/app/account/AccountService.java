package com.dataagent.app.account;

import com.fasterxml.jackson.annotation.JsonProperty;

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
import lombok.AccessLevel;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.experimental.Accessors;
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
    public record AccountProfileResponse(UUID userId, String username) { }
    public record RepositoryConfigurationResponse(@JsonProperty("repository") String repositoryName, @JsonProperty("tokenConfigured") boolean giteaTokenConfigured, boolean platformTokenConfigured, long configVersion,
                                           Instant updatedAt) { }
    public record RepositoryConfigurationBlocker(String sessionId, String title, @JsonProperty("repository") String repositoryName, String status) { }

    private final UserAccountPersistenceService userAccountPersistenceService;
    private final UserRepositoryConfigPersistenceService repositoryConfigPersistenceService;
    private final ChatSessionPersistenceService chatSessionPersistenceService;
    private final ChatRunPersistenceService chatRunPersistenceService;
    private final GitChangeSetPersistenceService gitChangeSetPersistenceService;
    private final PasswordEncoder passwords;
    private final TokenCipher cipher;
    private final GiteaClient giteaClient;

    @Transactional
    public AccountProfileResponse register(String username, String password) {
        String normalizedUsername = normalizeUsername(username);
        if (!normalizedUsername.matches("[a-z0-9_.-]{3,64}")) {
            throw invalid("用户名须为 3–64 位字母、数字、下划线、点或短横线。");
        }
        int passwordByteLength = password == null ? 0 : password.getBytes(StandardCharsets.UTF_8).length;
        if (passwordByteLength < 4 || passwordByteLength > 72) throw invalid("密码须为 4–72 个 UTF-8 字节。");
        UUID userId = UUID.randomUUID();
        try {
            userAccountPersistenceService.create(userId, normalizedUsername, passwords.encode(password));
        } catch (DuplicateKeyException exception) {
            throw new AccountException(409, "USERNAME_TAKEN", "用户名已被使用。");
        }
        repositoryConfigPersistenceService.create(userId);
        return new AccountProfileResponse(userId, normalizedUsername);
    }

    public static String normalizeUsername(String username) {
        return username == null ? "" : username.strip().toLowerCase(Locale.ROOT);
    }

    /** 调用方必须先开启短事务，再锁账号、读取配置并登记运行。 */
    @Transactional(propagation = Propagation.MANDATORY)
    public void lock(UUID userId) {
        if (!userAccountPersistenceService.lock(userId)) throw notFound();
    }

    public RepositoryConfigurationResponse configuration(UUID userId) {
        UserRepositoryConfigEntity stored = storedConfiguration(userId);
        return new RepositoryConfigurationResponse(stored.getMetricStoreRepository(), stored.getGiteaTokenCiphertext() != null,
                stored.getPlatformTokenCiphertext() != null, stored.getConfigVersion(), stored.getUpdatedAt());
    }

    /** 仅在执行指标查询时解密当前账号的平台令牌。 */
    public String platformToken(UUID userId) {
        String platformTokenCiphertext = storedConfiguration(userId).getPlatformTokenCiphertext();
        if (platformTokenCiphertext == null) {
            throw new AccountException(400, "PLATFORM_TOKEN_REQUIRED", "请先在账号设置中保存指标平台登录令牌。");
        }
        return cipher.decrypt(userId, platformTokenCiphertext);
    }

    @Transactional
    public RepositoryConfigurationResponse savePlatformToken(UUID userId, String platformToken, long expectedConfigVersion) {
        if (platformToken == null || !platformToken.matches("[!-~]+")) throw invalid("平台令牌须为非空的可见 ASCII 字符。");
        lock(userId);
        checkVersion(storedConfiguration(userId), expectedConfigVersion);
        repositoryConfigPersistenceService.updatePlatformToken(userId, cipher.encrypt(userId, platformToken));
        return configuration(userId);
    }

    public AccountToolContext toolContext(UUID userId) {
        UserRepositoryConfigEntity stored = storedConfiguration(userId);
        String giteaToken = null;
        String credentialErrorMessage = null;
        if (stored.getGiteaTokenCiphertext() != null) {
            try {
                giteaToken = cipher.decrypt(userId, stored.getGiteaTokenCiphertext());
            } catch (AccountException failure) {
                credentialErrorMessage = failure.getMessage();
            }
        }
        return new AccountToolContext(userId, stored.getMetricStoreRepository(), giteaToken, stored.getConfigVersion(), credentialErrorMessage);
    }

    @Transactional
    public RepositoryConfigurationResponse saveConfiguration(UUID userId, String repositoryInput, String giteaToken,
                                                     long expectedConfigVersion) {
        if (repositoryInput == null || repositoryInput.isBlank()) throw invalid("请提供仓库地址。");
        String normalizedRepositoryName;
        try {
            normalizedRepositoryName = giteaClient.repositoryName(repositoryInput);
        } catch (GitRepository.GitRepositoryException failure) {
            throw invalid("仓库地址须为 owner/repo 或当前 Gitea 实例的仓库 URL。");
        }
        if (giteaToken != null && !GiteaClient.validToken(giteaToken)) {
            throw invalid("token 格式无效，只能包含非空的可见 ASCII 字符；保留现有 token 请省略该字段。");
        }
        lock(userId);
        UserRepositoryConfigEntity current = storedConfiguration(userId);
        checkVersion(current, expectedConfigVersion);
        List<RepositoryConfigurationBlocker> blockers = blockers(userId);
        if (blockers.stream().anyMatch(item -> "RUNNING".equals(item.status()))) {
            throw new RepositoryConfigurationBlockedException("ACCOUNT_HAS_ACTIVE_RUN", "请等待当前账号的运行结束。", blockers);
        }
        boolean changingRepository = !Objects.equals(current.getMetricStoreRepository(), normalizedRepositoryName);
        if (changingRepository && !blockers.isEmpty()) {
            throw new RepositoryConfigurationBlockedException("PENDING_GIT_CHANGES", "更换仓库前请先处理草稿或确认提交结果。", blockers);
        }
        if (giteaToken == null && (changingRepository || current.getGiteaTokenCiphertext() == null)) {
            throw invalid("首次配置或更换仓库时必须提供 token。");
        }
        String giteaTokenCiphertext = giteaToken == null ? current.getGiteaTokenCiphertext() : cipher.encrypt(userId, giteaToken);
        repositoryConfigPersistenceService.updateConfiguration(userId, normalizedRepositoryName, giteaTokenCiphertext, expectedConfigVersion);
        return configuration(userId);
    }

    public List<RepositoryConfigurationBlocker> blockers(UUID userId) {
        List<ChatRunEntity> activeRuns = chatRunPersistenceService.activeForUser(userId);
        List<GitChangeSetEntity> pendingChanges = gitChangeSetPersistenceService.pendingForUser(userId);
        Set<String> sessionIds = new HashSet<>();
        activeRuns.forEach(run -> sessionIds.add(run.getSessionId()));
        pendingChanges.forEach(change -> sessionIds.add(change.getSessionId()));
        if (sessionIds.isEmpty()) return List.of();
        Map<String, String> titlesBySessionId = chatSessionPersistenceService.titlesBySessionIds(userId, sessionIds);
        List<RepositoryConfigurationBlocker> result = new ArrayList<>();
        for (ChatRunEntity run : activeRuns) {
            String title = titlesBySessionId.get(run.getSessionId());
            if (title != null) {
                result.add(new RepositoryConfigurationBlocker(run.getSessionId(), title, null, run.getRunStatus()));
            }
        }
        for (GitChangeSetEntity change : pendingChanges) {
            String title = titlesBySessionId.get(change.getSessionId());
            if (title != null) {
                result.add(new RepositoryConfigurationBlocker(change.getSessionId(), title, change.getRepositoryName(), change.getStatus()));
            }
        }
        result.sort(Comparator.comparing(RepositoryConfigurationBlocker::sessionId).thenComparing(RepositoryConfigurationBlocker::status));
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

    private static void checkVersion(UserRepositoryConfigEntity current, long expectedConfigVersion) {
        if (expectedConfigVersion != current.getConfigVersion()) {
            throw new AccountException(409, "CONFIG_VERSION_CONFLICT", "配置已更新，请刷新后重新提交。");
        }
    }

    private static AccountException invalid(String message) { return new AccountException(400, "INVALID_REQUEST", message); }
    private static AccountException notFound() { return new AccountException(404, "NOT_FOUND", "未找到请求的资源。"); }

    @Getter(AccessLevel.PACKAGE)
    @Accessors(fluent = true)
    static final class RepositoryConfigurationBlockedException extends AccountException {
        private final List<RepositoryConfigurationBlocker> blockers;

        RepositoryConfigurationBlockedException(String code, String message, List<RepositoryConfigurationBlocker> blockers) {
            super(409, code, message);
            this.blockers = List.copyOf(blockers);
        }
    }
}
