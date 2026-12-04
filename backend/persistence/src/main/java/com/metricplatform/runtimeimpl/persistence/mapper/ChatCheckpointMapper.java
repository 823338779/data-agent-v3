package com.metricplatform.runtimeimpl.persistence.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.metricplatform.runtimeimpl.persistence.entity.ChatCheckpointEntity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface ChatCheckpointMapper extends BaseMapper<ChatCheckpointEntity> {
    /** 在活动运行的写锁内，用本会话最后一条历史消息的 seq 记录快照边界。 */
    @Insert("""
            INSERT INTO chat_checkpoint (session_id, run_id, history_seq, state_data)
            SELECT m.session_id, #{runId}, m.seq, CAST(#{stateData} AS jsonb)
            FROM ai_session_event m WHERE m.session_id = #{sessionId} AND m.message_type IS NOT NULL
            ORDER BY m.seq DESC LIMIT 1
            """)
    void append(@Param("sessionId") String sessionId, @Param("runId") String runId, @Param("stateData") String stateData);
}
