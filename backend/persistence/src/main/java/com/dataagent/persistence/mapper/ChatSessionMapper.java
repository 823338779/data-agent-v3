package com.dataagent.persistence.mapper;

import java.util.UUID;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.dataagent.persistence.entity.ChatSessionEntity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 负责会话行的并发创建与软删除恢复。 */
@Mapper
public interface ChatSessionMapper extends BaseMapper<ChatSessionEntity> {
    // 让并发首次提问固定落在同一会话行，并在原会话已软删除时原地恢复。
    @Insert("""
            INSERT INTO chat_session(user_id,session_id,title) VALUES(#{userId},#{sessionId},#{title})
            ON CONFLICT (session_id) DO UPDATE SET title=EXCLUDED.title, created_at=CURRENT_TIMESTAMP, is_deleted=false,
                ods_source_id=NULL, ods_scope_version=NULL, git_repository=NULL, git_branch=NULL
            WHERE chat_session.user_id=EXCLUDED.user_id AND chat_session.is_deleted
            """)
    int createIfAbsent(@Param("userId") UUID userId, @Param("sessionId") String sessionId, @Param("title") String title);
}
