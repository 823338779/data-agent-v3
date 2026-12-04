package com.metricplatform.runtimeimpl.persistence.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.metricplatform.runtimeimpl.persistence.entity.ChatSessionEntity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/** 负责会话行的并发创建与加锁，为单会话串行写入提供边界。 */
@Mapper
public interface ChatSessionMapper extends BaseMapper<ChatSessionEntity> {
    // 让并发首次提问固定落在同一会话行，随后才能按该行串行判断活动 Run。
    @Insert("INSERT INTO chat_session(session_id,title) VALUES(#{sessionId},#{title}) ON CONFLICT DO NOTHING")
    void createIfAbsent(@Param("sessionId") String sessionId, @Param("title") String title);

    @Select("SELECT session_id FROM chat_session WHERE session_id=#{sessionId} FOR UPDATE")
    String lock(@Param("sessionId") String sessionId);
}
