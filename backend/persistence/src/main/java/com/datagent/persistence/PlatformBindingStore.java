package com.datagent.persistence;

import com.datagent.persistence.mapper.MemoryMapper;
import com.datagent.persistence.mapper.PlatformBindingMapper;
import com.datagent.persistence.mapper.SessionMapper;
import java.time.Instant;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Repository;

/** 保存唯一身份绑定并以条件更新防止旧请求覆盖新凭据。 */
@Repository
@RequiredArgsConstructor
public class PlatformBindingStore {
    /** 绑定读取和原子写入。 */
    private final PlatformBindingMapper bindings;
    /** 旧会话归属检查。 */
    private final SessionMapper sessions;
    /** 旧长期记忆归属检查。 */
    private final MemoryMapper memories;

    public record Binding(String accountId, String tenantId, UUID identityId, String subject,
                          String displayName, UUID credentialId, Instant expiresAt, String encryptedToken,
                          long version) {}

    public Binding find(String accountId) { return bindings.find(accountId); }

    public boolean hasExistingData(String agentKey) {
        return sessions.hasSessions(agentKey) || memories.hasMemory(agentKey);
    }

    public boolean put(Binding binding, long expectedVersion) {
        // 并发创建由唯一键裁决，后续更新校验版本和固定身份。
        int changed = expectedVersion == 0 ? bindings.insert(binding) : bindings.replace(binding, expectedVersion);
        return changed == 1;
    }

    public boolean disconnect(String accountId, long expectedVersion) {
        return bindings.disconnect(accountId, expectedVersion) == 1;
    }
}
