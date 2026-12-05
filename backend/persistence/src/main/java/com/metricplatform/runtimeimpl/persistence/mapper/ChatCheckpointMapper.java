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
    @Options(flushCache = Options.FlushCachePolicy.TRUE, useCache = false)
    @Select(value = """
            SELECT user_id, checkpoint_id, session_id, run_id, state_data, created_at
            FROM FINAL TABLE (
                INSERT INTO chat_checkpoint (user_id, session_id, run_id, state_data)
                VALUES (#{userId}, #{sessionId}, #{runId}, #{stateData})
            )
            """, affectData = true)
    ChatCheckpointEntity insertSnapshot(@Param("userId") UUID userId, @Param("sessionId") String sessionId, @Param("runId") String runId,
            @Param("stateData") String stateData);
}
