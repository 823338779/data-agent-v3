package com.metricplatform.runtimeimpl.persistence.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.metricplatform.runtimeimpl.persistence.entity.HistorySessionEntity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface HistorySessionMapper extends BaseMapper<HistorySessionEntity> {
    @Insert("""
            INSERT INTO ai_session (id, created_at, metadata)
            VALUES (#{sessionId}, CURRENT_TIMESTAMP AT TIME ZONE 'UTC', '{}')
            ON CONFLICT (id) DO NOTHING
            """)
    void createIfAbsent(@Param("sessionId") String sessionId);
}
