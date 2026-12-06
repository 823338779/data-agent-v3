package com.metricplatform.runtimeimpl.persistence.mapper;

import java.util.UUID;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.metricplatform.runtimeimpl.persistence.entity.ChatCheckpointEntity;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface ChatCheckpointMapper extends BaseMapper<ChatCheckpointEntity> {
    @Select("""
            SELECT c.* FROM chat_checkpoint c
            JOIN chat_run r ON r.user_id=c.user_id AND r.run_id=c.run_id
            WHERE c.user_id=#{userId} AND c.session_id=#{sessionId} AND r.status='COMPLETED'
            ORDER BY c.checkpoint_id DESC LIMIT 1
            """)
    ChatCheckpointEntity latestCompleted(@Param("userId") UUID userId, @Param("sessionId") String sessionId);

    @Options(flushCache = Options.FlushCachePolicy.TRUE, useCache = false)
    @Select(databaseId = "H2", value = """
            SELECT user_id, checkpoint_id, session_id, run_id, state_data, created_at
            FROM FINAL TABLE (INSERT INTO chat_checkpoint (user_id, session_id, run_id, state_data)
                VALUES (#{userId}, #{sessionId}, #{runId}, #{stateData}))
            """, affectData = true)
    @Select(value = """
            INSERT INTO chat_checkpoint (user_id, session_id, run_id, state_data)
            VALUES (#{userId}, #{sessionId}, #{runId}, CAST(#{stateData} AS jsonb))
            RETURNING user_id, checkpoint_id, session_id, run_id, state_data, created_at
            """, affectData = true)
    ChatCheckpointEntity insertSnapshot(@Param("userId") UUID userId, @Param("sessionId") String sessionId, @Param("runId") String runId,
            @Param("stateData") String stateData);
}
