package com.dataagent.persistence.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.dataagent.persistence.entity.ChatCheckpointEntity;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface ChatCheckpointMapper extends BaseMapper<ChatCheckpointEntity> {
}
