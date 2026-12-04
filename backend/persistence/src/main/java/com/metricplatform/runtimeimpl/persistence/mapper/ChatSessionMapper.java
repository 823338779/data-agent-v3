package com.metricplatform.runtimeimpl.persistence.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.metricplatform.runtimeimpl.persistence.entity.ChatSessionEntity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface ChatSessionMapper extends BaseMapper<ChatSessionEntity> {
    // 让并发首次提问固定落在同一会话行，随后才能按该行串行判断活动 Run。
    @Insert("INSERT INTO chat_session(thread_id,title) VALUES(#{thread},#{title}) ON CONFLICT DO NOTHING")
    void createIfAbsent(@Param("thread") String thread, @Param("title") String title);

    @Select("SELECT thread_id FROM chat_session WHERE thread_id=#{thread} FOR UPDATE")
    String lock(@Param("thread") String thread);
}
