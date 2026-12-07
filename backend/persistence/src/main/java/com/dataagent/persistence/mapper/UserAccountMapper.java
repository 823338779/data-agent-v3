package com.dataagent.persistence.mapper;

import java.util.UUID;

import com.dataagent.persistence.entity.UserAccountEntity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface UserAccountMapper {
    @Insert("INSERT INTO user_account(user_id, username, password_hash) VALUES(#{userId}, #{username}, #{passwordHash})")
    int insert(UserAccountEntity account);

    @Select("SELECT user_id FROM user_account WHERE user_id = #{userId} AND NOT is_deleted FOR UPDATE")
    UUID lock(@Param("userId") UUID userId);
}
