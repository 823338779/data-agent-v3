package com.dataagent.persistence.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.dataagent.persistence.entity.GitFileChangeEntity;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface GitFileChangeMapper extends BaseMapper<GitFileChangeEntity> {
}
