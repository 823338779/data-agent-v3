package com.dataagent.persistence.mapper;

import java.util.UUID;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.dataagent.persistence.entity.ChatSessionEntity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/** 负责会话行的并发创建与加锁，为单会话串行写入提供边界。 */
@Mapper
public interface ChatSessionMapper extends BaseMapper<ChatSessionEntity> {
    // 让并发首次提问固定落在同一会话行，随后才能按该行串行判断活动 Run。
    @Insert("""
            INSERT INTO chat_session(user_id,session_id,title) VALUES(#{userId},#{sessionId},#{title})
            ON CONFLICT (session_id) DO UPDATE SET title=EXCLUDED.title, created_at=CURRENT_TIMESTAMP, is_deleted=false
            WHERE chat_session.user_id=EXCLUDED.user_id AND chat_session.is_deleted
            """)
    int createIfAbsent(@Param("userId") UUID userId, @Param("sessionId") String sessionId, @Param("title") String title);

    @Select("SELECT session_id FROM chat_session WHERE user_id=#{userId} AND session_id=#{sessionId} AND NOT is_deleted FOR UPDATE")
    String lock(@Param("userId") UUID userId, @Param("sessionId") String sessionId);
}
