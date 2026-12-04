package com.metricplatform.runtimeimpl.persistence.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.metricplatform.runtimeimpl.persistence.entity.ChatMessageEntity;
import org.apache.ibatis.annotations.Mapper;

/** 映射会话消息表，供按运行写入和按会话读取消息。 */
@Mapper
public interface ChatMessageMapper extends BaseMapper<ChatMessageEntity> {}
