package com.metricplatform.runtimeimpl.persistence.mapper;

import java.util.UUID;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.metricplatform.runtimeimpl.persistence.entity.ChatRunEntity;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/** 访问运行表，并在追加消息或提交终态前锁定活动运行。 */
@Mapper
public interface ChatRunMapper extends BaseMapper<ChatRunEntity> {
    // 与终态更新使用同一行锁，已经结束的 Run 不再接收追加消息。
    @Select("SELECT session_id FROM chat_run WHERE user_id=#{userId} AND run_id=#{runId} AND status='RUNNING' FOR UPDATE")
    String lockActive(@Param("userId") UUID userId, @Param("runId") String runId);
}
