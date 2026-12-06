package com.dataagent.persistence.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.dataagent.persistence.entity.HistoryMessageEntity;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface HistoryMessageMapper extends BaseMapper<HistoryMessageEntity> {
}
