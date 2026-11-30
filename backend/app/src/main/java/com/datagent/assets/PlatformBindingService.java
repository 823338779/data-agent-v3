package com.datagent.assets;

import com.datagent.agent.AgentDefinition;
import com.datagent.assets.MetricPlatformIdentityClient.Identity;
import com.datagent.persistence.PlatformBindingStore;
import com.datagent.persistence.PlatformBindingStore.Binding;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/** 只为当前单用户账号加载凭据，后台运行不依赖浏览器请求上下文。 */
@Service
public class PlatformBindingService {
    public static final String ACCOUNT = "owner";
    /** 唯一账号绑定的原子持久化。 */
    private final PlatformBindingStore store;
    /** 到已配置平台校验提交的静态凭据。 */
    private final MetricPlatformIdentityClient platform;
    /** 只在服务端加解密凭据。 */
    private final PlatformCredentialCipher cipher;
    /** 用于识别当前 Agent 的存量数据。 */
    private final AgentDefinition agent;
    /** 统一判断当前令牌有效期。 */
    private final Clock clock;
    /** 存量数据原先归属的平台租户。 */
    private final String expectedTenant;
    /** 存量数据原先归属的只读账号 UUID。 */
    private final String expectedIdentity;

    PlatformBindingService(PlatformBindingStore store, MetricPlatformIdentityClient platform,
                           PlatformCredentialCipher cipher, AgentDefinition agent, Clock clock,
                           @Value("${agent.platform.expected.tenant.id:}") String expectedTenant,
                           @Value("${agent.platform.expected.identity.id:}") String expectedIdentity) {
        this.store = store;
        this.platform = platform;
        this.cipher = cipher;
        this.agent = agent;
        this.clock = clock;
        this.expectedTenant = expectedTenant.strip();
        this.expectedIdentity = expectedIdentity.strip();
    }

    enum State { UNBOUND, CONNECTED, DISCONNECTED, INVALID, UNAVAILABLE }

    public record BindingView(State state, long version, String tenantId, UUID identityId, String subject,
                              String displayName, UUID credentialId, Instant expiresAt) {}

    public BindingView bind(String token, long expectedVersion) {
        Binding current = store.find(ACCOUNT);
        if ((current == null ? 0 : current.version()) != expectedVersion) throw stale();
        Identity verified = platform.verify(token == null ? null : token.strip());

        // 固定首次身份，旧部署必须由运维确认已有数据的归属。
        if (current != null) {
            if (!sameIdentity(current, verified)) throw conflict("此 Agent 账号已绑定另一个指标平台身份");
        } else if (store.hasExistingData(agent.key()) || !expectedTenant.isEmpty() || !expectedIdentity.isEmpty()) {
            if (!expectedTenant.equals(verified.tenantId()) || !expectedIdentity.equals(verified.identityId().toString())) {
                throw conflict("存量数据需绑定部署配置指定的原指标平台身份");
            }
        }
        Binding next = new Binding(ACCOUNT, verified.tenantId(), verified.identityId(), verified.subject(),
                verified.displayName(), verified.credentialId(), verified.expiresAt(),
                cipher.encrypt(token.strip(), scope(verified.tenantId(), verified.identityId())), expectedVersion + 1);
        if (!store.put(next, expectedVersion)) throw stale();
        return view(next, State.CONNECTED);
    }

    public BindingView disconnect(long expectedVersion) {
        Binding current = store.find(ACCOUNT);
        // 先核对读取的绑定，避免并发首次写入后用空的旧快照构造回执。
        if ((current == null ? 0 : current.version()) != expectedVersion) throw stale();
        if (current == null) return view(null, State.UNBOUND);
        if (!store.disconnect(ACCOUNT, expectedVersion)) throw stale();
        return view(new Binding(ACCOUNT, current.tenantId(), current.identityId(), current.subject(),
                current.displayName(), null, null, null, expectedVersion + 1), State.DISCONNECTED);
    }

    public BindingView status() {
        Binding binding = store.find(ACCOUNT);
        if (binding == null) return view(null, State.UNBOUND);
        if (binding.encryptedToken() == null) return view(binding, State.DISCONNECTED);
        if (expired(binding)) return view(binding, State.INVALID);

        // 状态查询验证当前快照，失败不会写入绑定或覆盖并发的新版本。
        try {
            Identity verified = platform.verify(decrypt(binding));
            return view(binding, sameIdentity(binding, verified) && binding.credentialId().equals(verified.credentialId())
                    ? State.CONNECTED : State.INVALID);
        } catch (PlatformBindingFailure failure) {
            return view(binding, PlatformBindingFailure.INVALID.equals(failure.code()) ? State.INVALID : State.UNAVAILABLE);
        }
    }

    public String credential() {
        Binding binding = store.find(ACCOUNT);
        if (binding == null || binding.encryptedToken() == null) {
            throw new PlatformBindingFailure(HttpStatus.CONFLICT, PlatformBindingFailure.REQUIRED,
                    "请在账号设置中绑定指标平台令牌");
        }
        if (expired(binding)) throw invalidCredential();
        return decrypt(binding);
    }

    static PlatformBindingFailure invalidCredential() {
        return new PlatformBindingFailure(HttpStatus.CONFLICT, PlatformBindingFailure.INVALID,
                "指标平台令牌已失效，请在账号设置中更换令牌");
    }

    private boolean expired(Binding binding) {
        return binding.expiresAt() != null && !binding.expiresAt().isAfter(clock.instant());
    }

    private String decrypt(Binding binding) {
        return cipher.decrypt(binding.encryptedToken(), scope(binding.tenantId(), binding.identityId()));
    }

    private String scope(String tenant, UUID identity) {
        return String.join("\n", ACCOUNT, tenant, identity.toString(), platform.base().resolve("/api/mcp").toString());
    }

    private static boolean sameIdentity(Binding binding, Identity verified) {
        return binding.tenantId().equals(verified.tenantId()) && binding.identityId().equals(verified.identityId());
    }

    private static BindingView view(Binding binding, State state) {
        if (binding == null) return new BindingView(state, 0, null, null, null, null, null, null);
        return new BindingView(state, binding.version(), binding.tenantId(), binding.identityId(), binding.subject(),
                binding.displayName(), binding.credentialId(), binding.expiresAt());
    }

    private static PlatformBindingFailure stale() { return conflict("账号绑定已更新，请刷新后重试"); }

    private static PlatformBindingFailure conflict(String message) {
        return new PlatformBindingFailure(HttpStatus.CONFLICT, PlatformBindingFailure.CONFLICT, message);
    }
}
