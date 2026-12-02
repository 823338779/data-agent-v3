package com.datagent.persistence.mapper;

import com.datagent.persistence.SessionStore.Binding;
import java.util.UUID;
import org.apache.ibatis.annotations.*;

/** 建模会话的幂等创建和不可变来源读取。 */
@Mapper
public interface ModelingSessionMapper {
    String COLUMNS = "SELECT id,repository,base_branch,base_sha,last_confirmed_sha,branch_ready FROM agent_session WHERE account_id='owner' AND mode='MODELING' AND NOT is_deleted AND ";
    String INSERT = """
        INSERT INTO agent_session(id,agent_key,account_id,login_name,mode,request_key,repository,base_branch,base_sha,last_confirmed_sha)
        VALUES(#{id},#{agent},'owner',#{loginName},'MODELING',#{key},#{repo},#{branch},#{sha},#{sha}) ON CONFLICT(agent_key,request_key) DO NOTHING
        """;
    @Select(COLUMNS+"id=#{id}") Binding binding(String id);
    @Select(COLUMNS+"agent_key=#{agent} AND request_key=#{key}") Binding byRequest(String agent, UUID key);
    @Insert(INSERT) void reserve(String id, String agent, UUID key, String repo, String branch, String sha, String loginName);
    @Update("UPDATE agent_session SET branch_ready=true WHERE id=#{id} AND NOT branch_ready") void ready(String id);
}
