package com.metricplatform.runtimeimpl.persistence.mapper;

import java.util.UUID;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.metricplatform.runtimeimpl.persistence.entity.UserAccountEntity;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface UserAccountMapper extends BaseMapper<UserAccountEntity> {
    @Select("SELECT user_id FROM user_account WHERE user_id = #{userId} FOR UPDATE")
    UUID lock(@Param("userId") UUID userId);
}
