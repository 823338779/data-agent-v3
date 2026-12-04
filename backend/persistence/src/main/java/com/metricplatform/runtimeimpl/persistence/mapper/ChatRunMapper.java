package com.metricplatform.runtimeimpl.persistence.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.metricplatform.runtimeimpl.persistence.entity.ChatRunEntity;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface ChatRunMapper extends BaseMapper<ChatRunEntity> {
    // 与终态更新使用同一行锁，已经结束的 Run 不再接收追加消息。
    @Select("SELECT thread_id FROM chat_run WHERE run_id=#{run} AND status='RUNNING' FOR UPDATE")
    String lockActive(@Param("run") String run);
}
