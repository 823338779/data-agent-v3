package com.datagent.persistence.mapper;

import com.datagent.persistence.PlatformBindingStore.Binding;
import org.apache.ibatis.annotations.*;

/** PostgreSQL 对账号唯一键、身份固定和乐观并发的写入。 */
@Mapper
public interface PlatformBindingMapper {
    String COLUMNS = "agent_account_id, tenant_id, identity_id, subject, display_name, credential_id, expires_at, encrypted_token, version";
    String FIND = "SELECT " + COLUMNS + " FROM agent_platform_binding WHERE agent_account_id = #{accountId}";
    String INSERT = "INSERT INTO agent_platform_binding (" + COLUMNS + ") VALUES " + """
            (#{row.accountId}, #{row.tenantId}, #{row.identityId}, #{row.subject}, #{row.displayName},
             #{row.credentialId}, #{row.expiresAt}, #{row.encryptedToken}, #{row.version})
            ON CONFLICT (agent_account_id) DO NOTHING
            """;
    String REPLACE = """
            UPDATE agent_platform_binding SET subject = #{row.subject}, display_name = #{row.displayName},
                credential_id = #{row.credentialId}, expires_at = #{row.expiresAt},
                encrypted_token = #{row.encryptedToken}, version = #{row.version}
            WHERE agent_account_id = #{row.accountId} AND version = #{expectedVersion}
              AND tenant_id = #{row.tenantId} AND identity_id = #{row.identityId}
            """;
    String DISCONNECT = """
            UPDATE agent_platform_binding SET credential_id = NULL, expires_at = NULL,
                encrypted_token = NULL, version = version + 1
            WHERE agent_account_id = #{accountId} AND version = #{expectedVersion}
            """;

    @Select(FIND)
    Binding find(@Param("accountId") String accountId);

    @Insert(INSERT)
    int insert(@Param("row") Binding row);

    @Update(REPLACE)
    int replace(@Param("row") Binding row, @Param("expectedVersion") long expectedVersion);

    @Update(DISCONNECT)
    int disconnect(@Param("accountId") String accountId, @Param("expectedVersion") long expectedVersion);
}
