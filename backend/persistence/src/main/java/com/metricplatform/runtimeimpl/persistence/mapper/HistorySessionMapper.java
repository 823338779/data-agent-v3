package com.metricplatform.runtimeimpl.persistence.mapper;

import java.time.LocalDateTime;
import java.util.UUID;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.metricplatform.runtimeimpl.persistence.entity.HistorySessionEntity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface HistorySessionMapper extends BaseMapper<HistorySessionEntity> {
    @Insert("""
            INSERT INTO ai_session (user_id, id, created_at, metadata)
            VALUES (#{userId}, #{sessionId}, #{createdAt}, '{}')
            ON CONFLICT DO NOTHING
            """)
    void createIfAbsent(@Param("userId") UUID userId, @Param("sessionId") String sessionId,
            @Param("createdAt") LocalDateTime createdAt);
}
