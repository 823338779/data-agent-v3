package com.metricplatform.runtimeimpl.persistence.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.metricplatform.runtimeimpl.persistence.entity.GitFileChangeEntity;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface GitFileChangeMapper extends BaseMapper<GitFileChangeEntity> {
}
