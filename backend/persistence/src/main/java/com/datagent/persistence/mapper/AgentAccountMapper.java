package com.datagent.persistence.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/** 从业务库加载本次登录所需的密码哈希。 */
@Mapper
public interface AgentAccountMapper {
    // 登录名和稳定账号 ID 必须同时匹配，逻辑删除的账号无法登录。
    String FIND_PASSWORD_HASH = """
            SELECT password_hash FROM agent_account
            WHERE account_id = #{accountId} AND username = #{username} AND NOT is_deleted
            """;

    @Select(FIND_PASSWORD_HASH)
    String findPasswordHash(@Param("accountId") String accountId, @Param("username") String username);
}
