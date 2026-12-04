package com.metricplatform.runtimeimpl.persistence.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.metricplatform.runtimeimpl.persistence.entity.HistoryMessageEntity;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface HistoryMessageMapper extends BaseMapper<HistoryMessageEntity> {
}
