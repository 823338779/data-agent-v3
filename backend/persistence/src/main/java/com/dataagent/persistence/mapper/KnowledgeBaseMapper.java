package com.dataagent.persistence.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.dataagent.persistence.entity.KnowledgeBaseEntity;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface KnowledgeBaseMapper extends BaseMapper<KnowledgeBaseEntity> {
}
